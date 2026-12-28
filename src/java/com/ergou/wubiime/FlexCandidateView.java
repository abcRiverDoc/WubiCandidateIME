package com.ergou.wubiime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.HashMap;
import java.util.List;

/**
 * Flow / flex-box candidate strip.
 *
 * Unlike a horizontal ScrollView, this wraps chips onto as many rows as they
 * need, so several groups of candidates are visible at once above the
 * keyboard. WubiInputMethod adds it as the FIRST ROW of its own input view
 * (the framework candidates area is unused), so it is always above the keys
 * and can never be repositioned below the keyboard by an OEM skin.
 *
 * Layout idea follows the CyIME candidate chip strip + a CSS-like
 * flex-wrap line breaker; grouping is explicit so long candidate lists stay
 * readable instead of becoming one endless horizontal scroll.
 */
public class FlexCandidateView extends ViewGroup {

    public static final int TAG_PREV = -1000;
    public static final int TAG_NEXT = -1001;

    private final Context ctx;
    private final int skinLevel;
    private final float density;

    /**
     * Long-press a candidate to start drag-reordering; release with no move to
     * get the candidate menu instead. The host owns the real data, so the view
     * only reports the from/to indices.
     */
    public interface Host {
        void onCandidateLongPress(int index);
        void onCandidateMoved(int fromIndex, int toIndex);
        /** v4.0.101: horizontal swipe; dir -1 = previous group, +1 = next. */
        void onCandidatePageSwipe(int dir);
    }

    private Host host;

    public void setHost(Host h) { host = h; }

    // v4.0.101: horizontal swipe flips one candidate group, same as the
    // keyboard's 「上一组 / 下一组」 keys. Deliberately lives on the ViewGroup
    // (not the chips): a chip long-press still owns drag-reorder via dragLong,
    // which calls requestDisallowInterceptTouchEvent(true) before we ever
    // reach the swipe threshold. A short horizontal flick is intercepted here
    // before the chip sees the UP, so no accidental candidate is committed.
    private boolean swipeEnabled = true;
    private float swipeDownX, swipeDownY;
    private boolean swipeClaimed = false;

    public void setSwipeEnabled(boolean on) { swipeEnabled = on; }

    private List<String> texts;
    private int highlighted;
    private int groupStart;
    private int groupSize;
    private View.OnClickListener click;
    /** v6.6.892: optional display-index -> host-index map for a filtered
     *  chip list (e.g. the floating card hides AI candidates). When set,
     *  chip tags and highlight compare against the host index while badges
     *  and the colour ramp stay positional in the displayed list. */
    private int[] indexMap;
    private int minContentHeight = 0;
    /** Max chips per row; 0 = wrap by available width only (legacy behaviour). */
    private int maxColumns = 0;

    // v4.0.23: 视图池 + 真实刷新开销统计。
    // 借鉴青简 PC 的 QingjianFontCache / QingjianMeasureCache：那一端把「候选栏
    // 刷新一次」压到 8.5μs，靠的是跨帧复用字体与测量结果，绝不每次重建资源。
    // Android 的等价物就是复用 View —— 原来每击键 removeAllViews() + 重建
    // 6 个 FrameLayout/TextView/角标/Drawable，是这条热路径上最大的一笔分配。
    // 统计只在内存里累加，不落盘、不写 logcat（安全审计要求）。
    private static int sRenders, sCreated, sReused, sBgRebuilt;
    private static long sLastNanos, sMaxNanos;

    /** Per-render style snapshot: one object reused, zero allocation per key. */
    private static final class Style {
        float size;
        Typeface tf;
        int color;
        boolean gradient;
        int theme, level;
        boolean sphere;
        float scaledDensity;
        int hpad, vpad, badgePad;
    }

    private final Style renderStyle = new Style();
    private int styleGen = -1;   // v4.0.49: 样式代际，见 CandidateStyle.sGen

    // v4.0.14: 候选球内边距（dp）。vpad 决定球高与圆润度，宿主用它算 headroom
    // 预算时也用同一份常量，避免两边各拍一个数导致第二行候选被裁。
    // v4.0.15: vpad 16→18 球更高更圆；margin 提为常量并计入 rowHeightDp，
    // 修复「margin 加大到 10dp 后行高预算漏算 margin、第二行仍被裁 40dp」。
    private static final int CELL_HPAD_DP = 10;   // v4.0.40: 13 -> 10，候选更紧凑
    private static final int CELL_VPAD_DP = 18;
    private static final int CELL_MARGIN_DP = 4;   // v4.0.40: 10 -> 4，拉近候选间距

    // Drag-reorder state. The dragged chip follows the finger via translation
    // (so the flex layout below never has to re-run mid-drag); on release the
    // closest chip's index becomes the drop target.
    private boolean dragging;
    private View dragView;
    private int draggingIndex = -1;

    public FlexCandidateView(Context context) {
        super(context);
        ctx = context;
        skinLevel = KeySkin.level(context);
        density = context.getResources().getDisplayMetrics().density;
        // v4.0.31: 近黑底板，浅灰白底会吃掉黑球上的候选字对比度。
        setBackgroundColor(KeySkin.candidateStripColor());
        int p = dp(4);
        setPadding(p, p, p, p);
    }

    /** Pin the strip to at least this height so its parent never resizes. */
    public void setMinContentHeight(int px) {
        minContentHeight = px;
        requestLayout();
    }

    /**
     * v3.9.1: cap each row at N chips (default 3 from CandidateStyle.columns).
     * Rows are still allowed to grow without limit -- the caller wraps this
     * view in a ScrollView, so a tall grid never pushes the floating card out
     * of the transparent headroom (which would break caret following).
     */
    public void setMaxColumns(int n) {
        int v = n < 0 ? 0 : (n > 8 ? 8 : n);
        if (maxColumns == v) return;
        maxColumns = v;
        requestLayout();
    }

    public int maxColumns() { return maxColumns; }

    // v4.0.17: 悬浮框专用开关。悬浮框里不放翻页 chip（键盘功能键已能翻页），
    // 且候选球贴住标题栏下沿，消除球与框顶之间那一段明显空白。
    private boolean pagerChips = true;
    private boolean topTight = false;

    /** v4.0.17: 悬浮框取消「‹ 上一组 / 下一组 ›」快捷 chip。 */
    public void setPagerChipsEnabled(boolean on) {
        if (pagerChips == on) return;
        pagerChips = on;
        requestLayout();
    }

    /** v4.0.17: 首行候选球上边距归零，紧贴容器顶边。 */
    public void setTopTight(boolean on) {
        if (topTight == on) return;
        topTight = on;
        setPadding(getPaddingLeft(), on ? 0 : dp(4),
                getPaddingRight(), getPaddingBottom());
        requestLayout();
    }

    /** v4.0.16: 候选球上下内边距（dp），随折叠形态缩放。外屏缩小、内屏基准。 */
    private int vpadDp() {
        // v6.6.913: scale + 12dp floor live in Rust
        // (candlayout::cell_vpad_dp via NativeCore.candCellVpadDp).
        return NativeCore.candCellVpadDp(CELL_VPAD_DP,
                CandidateStyle.displayScale(ctx));
    }

    /**
     * v4.0.14: 一行候选球的真实高度（dp），供宿主算 headroom 预算。
     * v4.0.15: 改为返回「一行候选在 flex 布局里占用的总高度」，即
     * 文字行高（字号×1.4 含 includeFontPadding）+ 球上下内边距（vpad×2）
     * + 上下 margin（margin×2）。必须与 onMeasure 里
     * `ch = 球高 + topMargin + bottomMargin` 一致，否则行高预算漏算 margin、
     * 第二行（候选 4/5/6）仍被裁。加 +4 余量防四舍五入裁边。
     */
    public int rowHeightDp() {
        // v6.6.913: line + vpad*2 + margin*2 + 4, 24dp floor — Rust
        // (`candlayout::row_height_dp` via NativeCore.candRowHeightDp).
        return NativeCore.candRowHeightDp(lineHeightDp(), vpadDp(),
                CELL_MARGIN_DP, dp(24));
    }

    /** P1-4: content + typography signature for the floating card metrics cache. */
    public long contentSignature() {
        long h = 1L;
        if (texts != null) {
            for (int i = 0, n = texts.size(); i < n; i++) {
                String t = texts.get(i);
                h = 31L * h + (t == null ? 0 : t.hashCode());
            }
        }
        h = 31L * h + styleGen;
        h = 31L * h + maxColumns;
        h = 31L * h + rowHeightDp();
        return h;
    }

    /**
     * v4.0.28: desktop candidate_window.rs:92-120 derives the row height from
     * font metrics instead of a hard-coded text-size multiple. Keep the old
     * 1.4x as a FLOOR, so default fonts produce byte-identical layout; only a
     * custom font with taller ascent/descent lifts the budget and prevents the
     * last row from being clipped by headroom.
     */
    private static final HashMap<Long, Integer> sLineCache =
            new HashMap<Long, Integer>(8);

    private int lineHeightDp() {
        float sizeSp = CandidateStyle.textSize(ctx);
        // v6.6.913: the floor itself lives in Rust (candlayout::line_height_dp);
        // the measured branch below only lifts it when the font is taller.
        int fallback = NativeCore.candLineHeightDp(sizeSp, 0);
        Typeface tf = CandidateStyle.typeface(ctx);
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float sd = dm.scaledDensity > 0 ? dm.scaledDensity : density;
        long key = ((long) Float.floatToIntBits(sizeSp) << 32)
                ^ Float.floatToIntBits(sd)
                ^ (tf == null ? 0 : System.identityHashCode(tf));
        synchronized (sLineCache) {
            Integer hit = sLineCache.get(Long.valueOf(key));
            if (hit != null) return hit.intValue();
            int result = fallback;
            try {
                synchronized (sSizeCache) {
                    Paint p = sMeasurePaint;
                    p.setTypeface(tf != null ? tf : Typeface.DEFAULT);
                    p.setTextSize(sizeSp * sd);
                    Paint.FontMetricsInt fm = p.getFontMetricsInt();
                    if (fm != null && fm.bottom > fm.top) {
                        int measured = Math.round((fm.bottom - fm.top) / sd);
                        result = NativeCore.candLineHeightDp(sizeSp, measured);
                    }
                }
            } catch (Exception ignored) {
                result = fallback;
            }
            if (sLineCache.size() >= 16) sLineCache.clear();
            sLineCache.put(Long.valueOf(key), Integer.valueOf(result));
            return result;
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        // v4.0.66: when the adaptive controller is off, skip the two
        // nanoTime() reads and the synchronised call on every draw pass.
        if (!DrawQuality.tracking()) {
            super.dispatchDraw(canvas);
            return;
        }
        long t0 = System.nanoTime();
        super.dispatchDraw(canvas);
        DrawQuality.noteDrawNanos(System.nanoTime() - t0);
    }

    public void showCandidates(List<String> list, int highlightedIndex, int start,
                               int size, View.OnClickListener onClick) {
        showCandidates(list, highlightedIndex, start, size, onClick, null);
    }

    /** v6.6.892: same as above, with an explicit display -> host index map. */
    public void showCandidates(List<String> list, int highlightedIndex, int start,
                               int size, View.OnClickListener onClick, int[] map) {
        texts = list;
        highlighted = highlightedIndex;
        groupStart = start < 0 ? 0 : start;
        groupSize = size;
        click = onClick;
        indexMap = map;
        render();
    }

    private void render() {
        long t0 = System.nanoTime();
        Style st = renderStyle;
        // v4.0.6: candidates use the SAME hue ramp as the keyboard glyphs.
        // v4.0.49: 只有「样式代际」或屏幕密度变化时才重新读偏好 ——
        // 原来每次按键渲染都要读约 10 次 SharedPreferences。
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float sd = dm.scaledDensity > 0 ? dm.scaledDensity : density;
        if (styleGen != CandidateStyle.sGen || st.scaledDensity != sd) {
            styleGen = CandidateStyle.sGen;
            st.size = CandidateStyle.textSize(ctx);
            st.tf = CandidateStyle.typeface(ctx);
            st.color = CandidateStyle.color(ctx);
            st.gradient = CandidateStyle.gradientEnabled(ctx);
            st.theme = KeySkin.gradientTheme(ctx);
            st.level = KeySkin.brightnessLevel(ctx);
            st.sphere = KeySkin.sphereEnabled(ctx);
            st.scaledDensity = sd;
            st.hpad = dp(CELL_HPAD_DP);
            st.vpad = dp(vpadDp());
            st.badgePad = dp(12);
        }

        int total = texts == null ? 0 : texts.size();
        int end = Math.min(total, groupStart + groupSize);
        int count = Math.max(0, end - groupStart);
        // v4.0.17: 悬浮框里的「下一组 ›」快捷 chip 取消（连同「‹ 上一组」），
        // 翻页交给键盘的「上一组 / 下一组」功能键。键盘内候选条仍保留。
        boolean showPrev = pagerChips && groupStart > 0;
        boolean showNext = pagerChips && end < total;
        int want = count + (showPrev ? 1 : 0) + (showNext ? 1 : 0);

        // v4.0.23: trim the tail only. The chips that stay are reused as-is,
        // so a normal keystroke costs ZERO view/drawable allocations; only a
        // shrinking candidate list detaches the surplus chips.
        for (int i = getChildCount() - 1; i >= want; i--) removeViewAt(i);

        // v6.6.899 (batch 6): ONE batched JNI call for the whole visible
        // candidate strip (badge text + dim flag per slot) instead of two
        // JNI calls per chip. Slots are always 0..count-1 by definition.
        String[] chipLabels = new String[count];
        boolean[] chipDims = new boolean[count];
        NativeCore.candChipBatch(texts, groupStart, count, chipLabels, chipDims);

        int ci = 0;
        for (int i = groupStart; i < end; i++, ci++) {
            int real = (indexMap != null && i >= 0 && i < indexMap.length)
                    ? indexMap[i] : i;
            boolean hi = real == highlighted;
            int slot = i - groupStart;
            // Badge = the key that picks this candidate: candidate 1 = space
            // (no badge), 2/3/4 = ，/。/ /, then 5..9, 0 (10th) and a dimmed
            // positional number beyond that.
            // v6.6.899: badge table lives in rust_core/src/candlayout.rs.
            String badgeText = chipLabels[ci];
            boolean badgeDim = chipDims[ci];
            int cellColor = st.color;
            if (st.gradient) {
                // 10 chips span the whole ramp (same step as a keyboard
                // row), then repeat: neighbours are clearly different.
                float pos = (slot % 10) / 9f;
                cellColor = KeySkin.gradientColorAt(st.theme, st.level, pos);
            }
            // v4.0.32: 选中项不再整体 +22 —— 亮青色 +22 后基本就是白色
            // （用户反馈「第一行候选字体不要用白色」）。颜色本身保持饱和，
            // 选中感交给同色光晕 + 更亮的球面，见 applyCell。
            // v4.0.13: 候选文字恢复色带彩色（用户反馈字体全黑）。球体保持中性
            // 玻璃球、不再按色相染色，这样彩色文字在球面上对比清晰。
            // v4.0.17: 字号自适应——短字放大、长词按可用球宽缩小。
            String text = texts.get(i);
            float cellSize = fitTextSize(text, st.size, st.tf);
            ChipCell cell = cellAt(ci);
            applyCell(cell, st, text, badgeText, badgeDim, hi, cellSize, cellColor, 0);
            cell.setTag(Integer.valueOf(real));
        }
        if (showPrev) {
            ChipCell c = cellAt(ci++);
            applyCell(c, st, "‹ 上一组", null, false, false, st.size - 2,
                    0xFF0A5BC4, 0);
            c.setTag(Integer.valueOf(TAG_PREV));
        }
        if (showNext) {
            ChipCell c = cellAt(ci++);
            applyCell(c, st, "下一组 ›", null, false, false, st.size - 2,
                    0xFF0A5BC4, 0);
            c.setTag(Integer.valueOf(TAG_NEXT));
        }
        // v4.0.5: no placeholder chip when there is no composition; leaving the
        // strip empty keeps the blue outline while showing nothing else.
        // requestLayout() alone schedules one draw pass; an extra invalidate()
        // forced a second full redraw of the strip on every keystroke.
        requestLayout();
        finishRender(t0);
    }

    // v4.1.21: badge formatting lives in rust_core/src/uipure.rs; a failed
    // native call degrades to String.valueOf (same decimal text).
    private static String badgeNum(int n) {
        String r = NativeCore.badgeNum(n);
        return r != null ? r : String.valueOf(n);
    }

    private void finishRender(long t0) {
        long dt = System.nanoTime() - t0;
        sRenders++;
        sLastNanos = dt;
        if (dt > sMaxNanos) sMaxNanos = dt;
    }

    /**
     * v4.0.23: 候选刷新开销，供「统计」点按查看。全部是内存计数，
     * 不写日志、不落盘。复用率接近 100% 说明热路径上已经不再重建视图。
     */
    public static String perfSummary() {
        if (sRenders == 0) return "候选刷新：暂无数据";
        return "候选刷新 " + sRenders + " 次｜最近 "
                + String.format(java.util.Locale.US, "%.2f", sLastNanos / 1000000.0)
                + " ms｜峰值 "
                + String.format(java.util.Locale.US, "%.2f", sMaxNanos / 1000000.0)
                + " ms｜视图新建 " + sCreated + " / 复用 " + sReused
                + "｜背景重建 " + sBgRebuilt;
    }

    private final View.OnLongClickListener dragLong = new View.OnLongClickListener() {
        public boolean onLongClick(View v) {
            Object tag = v.getTag();
            if (!(tag instanceof Integer)) return false;
            dragging = true;
            draggingIndex = (Integer) tag;
            dragView = v;
            // The strip now lives inside a ScrollView: keep the drag gesture
            // from being stolen by the parent while reordering candidates.
            ViewParent vp = getParent();
            if (vp != null) vp.requestDisallowInterceptTouchEvent(true);
            v.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start();
            v.setAlpha(0.9f);
            return true;
        }
    };

    /**
     * v4.0.101: detect a short horizontal flick across the candidate strip.
     * Swipe left (dx<0) -> next group; swipe right -> previous group.
     * Guards:
     *  - disabled by switch -> never intercept;
     *  - drag-reorder in progress -> never intercept (long press owns it);
     *  - vertical-dominant movement -> never intercept (chip row scrolling
     *    lives in the parent ScrollView);
     *  - only one page flip per gesture (swipeClaimed latch).
     * The chip's own OnTouchListener stays untouched: a plain click still
     * commits the candidate, a long press still opens drag/menu.
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!swipeEnabled) return super.onInterceptTouchEvent(ev);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                swipeDownX = ev.getX();
                swipeDownY = ev.getY();
                swipeClaimed = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (swipeClaimed || dragging) break;
                float dx = ev.getX() - swipeDownX;
                float dy = ev.getY() - swipeDownY;
                if (Math.abs(dx) > dp(28)
                        && Math.abs(dx) > Math.abs(dy) * 1.6f
                        && host != null) {
                    swipeClaimed = true;
                    host.onCandidatePageSwipe(dx < 0 ? 1 : -1);
                    // Claim the rest of this gesture so no chip click fires.
                    return true;
                }
                break;
            default:
                break;
        }
        return super.onInterceptTouchEvent(ev);
    }

    /** v4.0.101: swallow the claimed swipe gesture (no chip click / menu). */
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (swipeClaimed) return true;
        return super.onTouchEvent(ev);
    }

    private final View.OnTouchListener dragTouch = new View.OnTouchListener() {
        private float downX, downY;
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (dragging && v == dragView) {
                        v.setTranslationX(e.getRawX() - downX);
                        v.setTranslationY(e.getRawY() - downY);
                    }
                    return false;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging && v == dragView) {
                        finishDrag(v, e.getRawX(), e.getRawY(), downX, downY);
                    }
                    return false;
            }
            return false;
        }
    };

    private void finishDrag(View v, float rawX, float rawY,
                            float downX, float downY) {
        int from = draggingIndex;
        boolean moved = Math.hypot(rawX - downX, rawY - downY) > dp(14);
        dragging = false;
        dragView = null;
        draggingIndex = -1;
        ViewParent vp = getParent();
        if (vp != null) vp.requestDisallowInterceptTouchEvent(false);
        v.animate().scaleX(1f).scaleY(1f).translationX(0).translationY(0)
                .setDuration(120).start();
        v.setAlpha(1f);
        if (host == null) return;
        if (moved) {
            int to = findIndexAt(rawX, rawY, from);
            if (to >= 0 && to != from) host.onCandidateMoved(from, to);
        } else {
            host.onCandidateLongPress(from);
        }
    }

    /** Closest candidate chip (excluding the dragged one) to a screen point. */
    private int findIndexAt(float rawX, float rawY, int exclude) {
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        float lx = rawX - loc[0], ly = rawY - loc[1];
        int best = -1;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            Object tag = c.getTag();
            if (!(tag instanceof Integer)) continue;
            int idx = (Integer) tag;
            if (idx < 0 || idx == exclude) continue;
            float cx = c.getLeft() + c.getWidth() / 2f;
            float cy = c.getTop() + c.getHeight() / 2f;
            double d = (lx - cx) * (lx - cx) + (ly - cy) * (ly - cy);
            if (d < bestD) { bestD = d; best = idx; }
        }
        return best;
    }

    // v4.0.21: 借鉴青简 PC 的 QingjianMeasureCache / QingjianFontCache。
    // 字号拟合每帧对同一批候选反复测量；原实现每个候选都 new Paint()
    // 并做 1~3 次 measureText，属于输入热路径上的对象分配。现在复用一份
    // Paint + 有界结果缓存（256 条，超限整表清空），key 含字体实例 /
    // 基准字号 / 缩放密度 / 可用宽 / 文本，任一变化自动失效。
    // 缓存只保存最终字号，命中时返回值逐位不变 ⇒ 绘制结果逐像素不变。
    private static final Paint sMeasurePaint = new Paint();
    // v4.0.24: 缓存 key 从 String 拼接改成 64 位混合哈希（借鉴青简
    // QingjianMeasureCache 的数值键思路）。原来每个候选每击键都要
    // new 一个 "\"id|base|sd|w|text\"" —— 这是候选热路径上仅剩的
    // 每键 String 分配。Long 自动装箱走 LongCache(-128..127) 之外仍会
    // 分配一个小对象，但比一整条拼接 String 便宜一个数量级。
    // 哈希含文本长度 + 逐字符多项式 + 字体/字号/宽度/密度，冲突概率
    // 极低；万一冲突，后果只是该候选拿到相邻档字号（视觉微调），不崩溃。
    private static final HashMap<Long, Float> sSizeCache =
            new HashMap<Long, Float>(128);
    private static final int SIZE_CACHE_MAX = 256;

    /**
     * v4.0.21: 借鉴青简 QingjianVisualWidth —— 按「视觉宽度」而不是
     * String.length() 分级：中文=1、数字=0.55、拉丁字母=0.60、中文标点=0。
     * 旧实现让 4 个汉字和 4 个字母拿同一档字号，英文候选被无谓缩小。
     */
    private static float visualWidth(String s) {
        // v4.1.21: width table lives in rust_core/src/uipure.rs; NaN (failed
        // call) degrades to 0 width, so fitTextSize keeps its largest factor
        // and the Paint measurement loop still shrinks to fit.
        float w = NativeCore.visualWidth(s);
        return Float.isNaN(w) ? 0f : w;
    }

    /**
     * v4.0.17: 候选字号自适应（借鉴青简 PC 的 font_point 按内容/DPI 分离）。
     * v4.0.21: 分级依据由字数改为视觉宽度，并加测量缓存 + Paint 复用。
     * 再按屏幕宽与列数算出单个球可容纳的文字宽度，用 Paint 实测逐级收敛，
     * 避免长词撑破悬浮框。只在 render() 里对每个候选算一次，不进 onMeasure。
     */
    private float fitTextSize(String s, float base, Typeface tf) {
        if (s == null || s.length() == 0) return base;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float sd = dm.scaledDensity > 0 ? dm.scaledDensity : density;
        int cols = maxColumns > 0 ? maxColumns : 3;
        int avail = dm.widthPixels - dp(16) - dp(CELL_MARGIN_DP * 2);
        int maxTextW = Math.max(dp(56),
                avail / cols - dp(CELL_HPAD_DP * 2 + 12));
        long key = sizeCacheKey(s, tf, base, sd, maxTextW);
        // 一次同步块覆盖「查缓存 → 测量 → 写缓存」，Paint 也被同一把锁保护；
        // 命中时只有一次 HashMap.get，不再有任何测量或字符串分配。
        synchronized (sSizeCache) {
            Float hit = sSizeCache.get(Long.valueOf(key));
            if (hit != null) return hit.floatValue();

            float vw = visualWidth(s);
            // v6.6.899: factor table lives in rust_core/src/candlayout.rs.
            float factor = NativeCore.candFitFactor(vw);
            float size = base * factor;
            float floor = Math.max(13f, base * 0.62f);
            Paint p = sMeasurePaint;
            p.setTypeface(tf != null ? tf : Typeface.DEFAULT);
            for (int i = 0; i < 3; i++) {
                p.setTextSize(size * sd);
                float mw = p.measureText(s);
                if (mw <= maxTextW) break;
                size = Math.max(floor, size * maxTextW / Math.max(1f, mw));
            }
            float result = Math.max(floor, size);
            if (sSizeCache.size() >= SIZE_CACHE_MAX) sSizeCache.clear();
            sSizeCache.put(Long.valueOf(key), Float.valueOf(result));
            return result;
        }
    }

    /** No-allocation 64-bit cache key: content + length + font/base/width/density.
     *  v4.1.22: hash recurrence lives in rust_core/src/renderutil.rs; a failed
     *  call returns 0 (a constant key only affects cache hits, never layout). */
    private static long sizeCacheKey(String s, Typeface tf, float base,
                                     float sd, int maxTextW) {
        return NativeCore.sizeCacheKey(s,
                tf == null ? 0 : System.identityHashCode(tf),
                Float.floatToIntBits(base), Float.floatToIntBits(sd), maxTextW);
    }

    /**
     * v4.0.23: one recycled candidate cell. A FrameLayout wrapping the text
     * plus an optional number-key badge at the top-left (a real TextView, not
     * canvas drawing — an onDraw badge did not show up on some OEMs).
     *
     * Every visual property is remembered so applyCell() can skip the call
     * when it did not change: TextView.setText/setTextSize/setBackground all
     * schedule a layout even for an identical value, which is exactly the
     * per-keystroke churn we are removing.
     */
    private static final class ChipCell extends FrameLayout {
        TextView text;
        TextView badge;
        View.OnClickListener clickRef;
        String lastText, lastBadge;
        Typeface tf;
        float textPx = -1f, badgePx = -1f;
        int textColor, padLeft = -1, padV = -1;
        int bgKey = Integer.MIN_VALUE, badgeKey = Integer.MIN_VALUE;
        // v4.0.24: 高亮在候选间移动时，旧高亮 cell 要退回普通背景、新高亮
        // cell 要换成高亮背景。原来每次都调 KeySkin.chip() 新建 Drawable ——
        // 球体模式下这是 4 个 Paint + 一次 shader 查表 + 一个 ColorFilter。
        // 借鉴青简 GPU 版「预渲染资源跨帧复用」，每个池化 cell 自持两份
        // 背景（normal / highlighted），高亮移动只是切换引用，稳态 0 分配。
        // key 里含 level / sphere，换皮肤时惰性重建。
        Drawable bgNormal, bgHi;
        int bgStyleKey = Integer.MIN_VALUE;
        Drawable[] badgeBgs;   // [0]=normal [1]=hi [2]=dim
        // v4.0.32: 同色光晕（setShadowLayer）的缓存键，稳态不再重复设置。
        int glowColor = Integer.MIN_VALUE;
        float glowRadius = -1f;

        ChipCell(Context c) { super(c); }
    }

    /** Fetch (or lazily create) the chip at this slot in the reuse pool. */
    private ChipCell cellAt(int idx) {
        if (idx < getChildCount()) {
            View v = getChildAt(idx);
            if (v instanceof ChipCell) {
                sReused++;
                return (ChipCell) v;
            }
        }
        ChipCell cell = new ChipCell(ctx);
        cell.setMinimumWidth(dp(48));
        TextView t = new TextView(ctx);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        cell.text = t;
        cell.addView(t, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        // Long-press -> drag reorder; the touch listener observes the whole
        // gesture (returning false) while click/long-click still work.
        cell.setOnTouchListener(dragTouch);
        cell.setOnLongClickListener(dragLong);
        addView(cell, params());
        sCreated++;
        return cell;
    }

    /**
     * Push one candidate into a pooled cell, touching only what changed.
     * `size` is sp; the px comparison inside uses the cached scaledDensity so
     * a display / font-scale change still re-applies the size.
     */
    private void applyCell(ChipCell cell, Style st, String text, String badgeText,
                           boolean badgeDim, boolean hi, float size, int color,
                           int accent) {
        TextView t = cell.text;
        if (!text.equals(cell.lastText)) {
            cell.lastText = text;
            t.setText(text);
        }
        float px = size * st.scaledDensity;
        if (cell.textPx != px) {
            cell.textPx = px;
            t.setTextSize(size);
        }
        if (cell.tf != st.tf) {
            cell.tf = st.tf;
            t.setTypeface(st.tf);
        }
        if (cell.textColor != color) {
            cell.textColor = color;
            t.setTextColor(color);
        }
        // v4.0.32: 用「同色光晕」把字提亮 —— 核心笔画保持饱和色，外围一圈
        // 同色半透明模糊，黑底上看起来更亮、更立体，又不会把颜色洗成白。
        // 硬件加速画布对 drawText 的 shadowLayer 是原生支持的，单次 drawText
        // 多一个模糊批次，不新增对象；值不变时不重复调用。
        // v6.6.895: 键盘背景全透明 —— 深色候选字改极淡冷白 halo 托底，
        // 深色应用背景上提亮可读、浅色背景上不糊；半径收紧保证字形锐利。
        // v6.6.915: glow colour/radius pair lives in Rust (renderutil::cand_glow).
        int[] glow = NativeCore.candGlow(hi);
        int glowCd = (glow != null && glow.length >= 2) ? glow[0] : (hi ? 0xE6F2F8 : 0xCCF2F8);
        float glowR = dp((glow != null && glow.length >= 2) ? glow[1] : (hi ? 2 : 1));
        int glowC = glowCd;
        if (cell.glowColor != glowC || cell.glowRadius != glowR) {
            cell.glowColor = glowC;
            cell.glowRadius = glowR;
            t.setShadowLayer(glowR, 0f, 0f, glowC);
        }
        // v4.0.41: 全透明候选在淡白条上仍然发虚 —— 加一层半透明浅灰蓝底，
        // 不抢眼但能把深色候选字托住；选中项更亮一点并带细描边。
        if (cell.bgNormal == null) {
            cell.bgNormal = KeySkin.candChip(ctx, false);
            cell.bgHi = KeySkin.candChip(ctx, true);
            cell.bgKey = Integer.MIN_VALUE;
        }
        int bgKey = hi ? 1 : 0;
        if (cell.bgKey != bgKey) {
            cell.bgKey = bgKey;
            t.setBackground(hi ? cell.bgHi : cell.bgNormal);
        }
        // Extra left padding keeps the top-left badge clear of short words.
        int left = st.hpad + (badgeText == null ? 0 : st.badgePad);
        if (cell.padLeft != left || cell.padV != st.vpad) {
            cell.padLeft = left;
            cell.padV = st.vpad;
            t.setPadding(left, st.vpad, st.hpad, st.vpad);
        }
        if (cell.clickRef != click) {
            cell.clickRef = click;
            cell.setClickable(click != null);
            cell.setOnClickListener(click);
        }
        if (badgeText == null) {
            if (cell.badge != null && cell.badge.getVisibility() != GONE) {
                cell.badge.setVisibility(GONE);
            }
            return;
        }
        if (cell.badge == null) {
            TextView b = new TextView(ctx);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setIncludeFontPadding(false);
            b.setPadding(dp(3), dp(1), dp(3), dp(1));
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            blp.leftMargin = dp(2);
            blp.topMargin = dp(2);
            cell.addView(b, blp);
            cell.badge = b;
        }
        TextView b = cell.badge;
        if (!badgeText.equals(cell.lastBadge)) {
            cell.lastBadge = badgeText;
            b.setText(badgeText);
        }
        // v6.6.915: the three-state badge palette + font size lives in Rust
        // (renderutil::badge_style via NativeCore.candBadgeStyle).
        int bKey = badgeDim ? 2 : (hi ? 1 : 0);
        int[] badge = NativeCore.candBadgeStyle(bKey);
        int badgeSize = (badge != null && badge.length >= 3) ? badge[2]
                : (badgeDim ? 10 : 11);
        int badgeBg = (badge != null && badge.length >= 3) ? badge[0]
                : (badgeDim ? 0xFF2A3240 : (hi ? 0xFF3A72C8 : 0xFF244B86));
        int badgeFg = (badge != null && badge.length >= 3) ? badge[1]
                : (badgeDim ? 0xFF8A94A3 : (hi ? 0xFFE8F0FF : 0xFFC8D8EE));
        float bpx = badgeSize * st.scaledDensity;
        if (cell.badgePx != bpx) {
            cell.badgePx = bpx;
            b.setTextSize(badgeSize);
        }
        // v4.0.24: 角标三态背景同样池化在 cell 内，高亮移动不再 new。
        if (cell.badgeKey != bKey) {
            cell.badgeKey = bKey;
            if (cell.badgeBgs == null) cell.badgeBgs = new Drawable[3];
            if (cell.badgeBgs[bKey] == null) {
                GradientDrawable g = new GradientDrawable();
                g.setCornerRadius(dp(4));
                g.setColor(badgeBg);
                cell.badgeBgs[bKey] = g;
            }
            // v4.0.31: 角标文字也不再用纯白，改浅蓝灰（配色来自 Rust）。
            b.setTextColor(badgeFg);
            b.setBackground(cell.badgeBgs[bKey]);
        }
        if (b.getVisibility() != VISIBLE) b.setVisibility(VISIBLE);
    }

    private LayoutParams params() {
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(CELL_MARGIN_DP);
        lp.rightMargin = dp(CELL_MARGIN_DP);
        lp.topMargin = dp(CELL_MARGIN_DP);
        lp.bottomMargin = dp(CELL_MARGIN_DP);
        return lp;
    }

    // ------------------------------------------------------------------
    // flex-wrap measurement / layout
    // ------------------------------------------------------------------

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        // v6.6.899: the flow-wrap grid arithmetic lives in
        // rust_core/src/candlayout.rs; the view only measures its children
        // and applies the returned plan.
        int[] cells = collectCells(width);
        GridPlan plan = gridPlan(cells, width, width - getPaddingLeft() - getPaddingRight());
        int desiredW = plan.usedW;
        int desiredH = Math.max(plan.usedH, minContentHeight);
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = getMeasuredWidth();
        // Children were measured in onMeasure; reuse the same plan so layout
        // can never drift from the measured positions.
        int[] cells = collectCells(width);
        GridPlan plan = gridPlan(cells, width, width - getPaddingLeft() - getPaddingRight());
        int idx = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (c.getVisibility() == GONE) continue;
            int cx = plan.x[idx];
            int cy = plan.y[idx];
            idx++;
            c.layout(cx, cy, cx + c.getMeasuredWidth(), cy + c.getMeasuredHeight());
        }
    }

    /** Flat cell boxes for the visible children: [w, h, l, t, r, b] each,
     *  after measuring them at the given width. */
    private int[] collectCells(int width) {
        int avail = width - getPaddingLeft() - getPaddingRight();
        int n = 0;
        for (int i = 0; i < getChildCount(); i++) {
            if (getChildAt(i).getVisibility() != GONE) n++;
        }
        int[] cells = new int[n * 6];
        int k = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (c.getVisibility() == GONE) continue;
            ViewGroup.MarginLayoutParams lp =
                    (ViewGroup.MarginLayoutParams) c.getLayoutParams();
            c.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            cells[k] = c.getMeasuredWidth();
            cells[k + 1] = c.getMeasuredHeight();
            cells[k + 2] = lp.leftMargin;
            cells[k + 3] = lp.rightMargin;
            cells[k + 4] = lp.topMargin;
            cells[k + 5] = lp.bottomMargin;
            k += 6;
        }
        return cells;
    }

    /** Run the native grid planner; falls back to a single column if the
     *  library is unavailable so the view never loses its children. */
    private GridPlan gridPlan(int[] cells, int width, int avail) {
        int[] out = NativeCore.candFlowGrid(cells, getPaddingLeft(), getPaddingTop(),
                getPaddingRight(), getPaddingBottom(), width, maxColumns, topTight,
                minContentHeight);
        if (out == null || out.length < 2) {
            GridPlan g = new GridPlan();
            int n = cells.length / 6;
            g.x = new int[n];
            g.y = new int[n];
            int y = getPaddingTop();
            for (int i = 0; i < n; i++) {
                g.x[i] = getPaddingLeft();
                g.y[i] = y;
                y += cells[i * 6 + 1] + cells[i * 6 + 5];
            }
            g.usedW = avail + getPaddingLeft() + getPaddingRight();
            g.usedH = y;
            return g;
        }
        int n = (out.length - 2) / 2;
        GridPlan g = new GridPlan();
        g.x = new int[n];
        g.y = new int[n];
        for (int i = 0; i < n; i++) {
            g.x[i] = out[i * 2];
            g.y[i] = out[i * 2 + 1];
        }
        g.usedW = out[out.length - 2];
        g.usedH = out[out.length - 1];
        return g;
    }

    private static final class GridPlan {
        int[] x;
        int[] y;
        int usedW;
        int usedH;
    }

    @Override
    protected ViewGroup.LayoutParams generateDefaultLayoutParams() {
        return new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
    }

    public static class LayoutParams extends ViewGroup.MarginLayoutParams {
        public LayoutParams(int w, int h) { super(w, h); }
    }

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }
}
