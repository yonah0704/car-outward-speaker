package com.car.talk;

/**
 * 纯 Java 电源状态去抖状态机（不依赖 Android，可在主机 JVM 上直接单测）。
 *
 * 输入：每次轮询读到的 car.basic.power_mode 原始值（字符串）。
 * 实测映射（2026-12-29 实车，250ms 轮询）：
 *   2 = ON（车辆上电/运行）
 *   0 = OFF（熄火/下电）
 *   3 = 瞬时过渡（实测 <250ms，不能用来触发任何事件）
 *   1 = 未观察到；其他值 = 无效/未配备
 *
 * 规则（对应启动/熄火音效计划）：
 *   - 只在稳定值 0/2 上做边沿；
 *   - 候选值必须连续保持 >= DEBOUNCE_MS 才升级为稳定值，过滤 2→0→2 这类快速抖动；
 *   - 3 / 无效值会打断候选，但不改变稳定值；
 *   - 第一次读到的有效稳定值只建立基线，不产生启动/熄火事件
 *     （探针在车辆已 ON 时启动，不能误报“启动”）。
 */
public final class PowerStateMachine {
    public static final int UNKNOWN = -1;
    public static final int OFF = 0;
    public static final int ON = 2;
    public static final int TRANSITION = 3;
    public static final int INVALID = Integer.MIN_VALUE;
    public static final long DEBOUNCE_MS = 500L;

    /** 一次 offer() 的结果。 */
    public static final class Step {
        public final int prevStable;
        public final int stable;
        public final boolean baseline;      // 首次建立基线
        public final boolean changed;       // stable 发生变化（含基线）
        public final String event;          // "POWER_ON" / "POWER_OFF" / null
        public final long heldMs;           // 候选连续保持时长
        public final boolean transientSeen; // 本次采样是过渡值/无效值

        Step(int prevStable, int stable, boolean baseline, boolean changed,
             String event, long heldMs, boolean transientSeen) {
            this.prevStable = prevStable;
            this.stable = stable;
            this.baseline = baseline;
            this.changed = changed;
            this.event = event;
            this.heldMs = heldMs;
            this.transientSeen = transientSeen;
        }
    }

    private int stable = UNKNOWN;
    private int candidate = INVALID;
    private long candidateSince = 0L;

    public int stable() { return stable; }
    public int candidate() { return candidate; }
    public long candidateSince() { return candidateSince; }

    public void reset() {
        stable = UNKNOWN;
        candidate = INVALID;
        candidateSince = 0L;
    }

    /** 把原始字符串归类为 ON / OFF / TRANSITION / INVALID。null、空、非整数都是 INVALID。 */
    public static int classify(String raw) {
        if (raw == null) return INVALID;
        String s = raw.trim();
        if (s.length() == 0) return INVALID;
        try {
            int v = Integer.parseInt(s);
            if (v == ON || v == OFF) return v;
            if (v == TRANSITION) return TRANSITION;
            return INVALID;
        } catch (NumberFormatException e) {
            return INVALID;
        }
    }

    public Step offer(long nowElapsedMs, int raw) {
        if (raw != ON && raw != OFF) {
            candidate = INVALID;
            candidateSince = 0L;
            return new Step(stable, stable, false, false, null, 0L, true);
        }
        if (stable == UNKNOWN) {
            int prev = stable;
            stable = raw;
            candidate = raw;
            candidateSince = nowElapsedMs;
            return new Step(prev, stable, true, true, null, 0L, false);
        }
        if (raw == stable) {
            candidate = raw;
            candidateSince = nowElapsedMs;
            return new Step(stable, stable, false, false, null, 0L, false);
        }
        if (raw != candidate) {
            candidate = raw;
            candidateSince = nowElapsedMs;
            return new Step(stable, stable, false, false, null, 0L, false);
        }
        long held = nowElapsedMs - candidateSince;
        if (held < DEBOUNCE_MS) {
            return new Step(stable, stable, false, false, null, held, false);
        }
        int prev = stable;
        stable = raw;
        candidateSince = nowElapsedMs;
        String ev = null;
        if (prev == OFF && stable == ON) ev = "POWER_ON";
        else if (prev == ON && stable == OFF) ev = "POWER_OFF";
        return new Step(prev, stable, false, true, ev, held, false);
    }

    public static String stableName(int v) {
        switch (v) {
            case OFF: return "OFF";
            case ON: return "ON";
            case UNKNOWN: return "UNKNOWN";
            case TRANSITION: return "TRANSITION";
            default: return "INVALID_" + v;
        }
    }
}
