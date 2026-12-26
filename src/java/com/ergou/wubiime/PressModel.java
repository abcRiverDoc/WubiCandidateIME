package com.ergou.wubiime;

import java.util.ArrayList;
import java.util.List;

/**
 * v4.0.56 — unified key press model (借鉴 WindInputAndroid 的
 * {@code press(PressKey, KeySource) -> ops} 事件模型).
 *
 * <p>一次按键被描述为一个不可变的 {@link PressKey}；规划阶段产出一条有序的
 * {@link PressOp} 序列；执行阶段按序跑完。点击 / 滑动 / 长按三条原本各自分流的
 * 入口从此共用同一种描述，新增动作只需追加一个 op，不必再往三个 switch 里塞分支。
 *
 * <p>刻意用接口 + 匿名实现而非 Java 8 lambda：编译目标是 -source 8，避免依赖
 * D8 的 lambda desugaring，让 JNI/构建链保持零变化。
 */
public final class PressModel {
    private PressModel() {
    }

    /** 触发来源：点击 / 滑动 / 长按。 */
    public enum KeySource {
        TAP, SWIPE, LONG_PRESS
    }

    /** 一次按键的不可变描述。 */
    public static final class PressKey {
        public final String label;       // 滑动时的 action id；点击/长按时的键 label
        public final KeySource source;   // 来源
        public final int dir;            // SWIPE_UP..SWIPE_RIGHT；非滑动为 0
        public final String origin;      // 触发键的原始 label（upper 等动作需要）

        public PressKey(String label, KeySource source, int dir, String origin) {
            this.label = label;
            this.source = source;
            this.dir = dir;
            this.origin = origin;
        }

        public static PressKey tap(String label) {
            return new PressKey(label, KeySource.TAP, 0, label);
        }

        public static PressKey swipe(String action, int dir, String origin) {
            return new PressKey(action, KeySource.SWIPE, dir, origin);
        }

        public static PressKey longPress(String action) {
            return new PressKey(action, KeySource.LONG_PRESS, 0, action);
        }
    }

    /** 一个可执行操作。 */
    public interface PressOp {
        void run();
    }

    /** 有序 op 序列：先规划完整列表，再一次性执行。 */
    public static final class PressOps {
        private final List<PressOp> ops = new ArrayList<PressOp>();

        public PressOps add(PressOp op) {
            if (op != null) ops.add(op);
            return this;
        }

        public int size() {
            return ops.size();
        }

        public PressOp get(int i) {
            return ops.get(i);
        }

        public void runAll() {
            for (int i = 0; i < ops.size(); i++) {
                ops.get(i).run();
            }
        }
    }
}
