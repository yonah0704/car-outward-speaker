package com.car.talk;

/**
 * 档位状态机（纯 Java，主机 JVM 可直接单测）。
 *
 * 信号源：car.basic.gear_status（GWM_TGS_LEVER 经 tgsFuelCodeTable 映射后的档杆位置）。
 * 实车编码（2026-12-30 多轮换挡确认）：
 *   3 = P 驻车，4 = R 倒挡，0 = N 空挡，2 = D 前进，5 = M 手动（同款 GWM 适配服务编码，本车未实测），
 *   -1 = 无效/OFF。
 *
 * 换挡过程中 gear_status 会经过中间值（D→N→R→P 实测 2→0→4→0→3，每个中间值只停留
 * 0.25–0.75s），所以候选档位必须连续保持 >= HOLD_MS（1s）才升级为稳定档位并产生事件；
 * 中间值不会触发音效。
 *
 * 电源 OFF 时 gear_status 约 9s 后变 -1，本状态机在 powerStable != ON 时直接复位，
 * 下次上电第一次稳定档位只建立基线、不触发（避免启动时误播 P 档音效）。
 */
public final class GearStateMachine {
    public static final String UNKNOWN = "";
    public static final String P = "P";
    public static final String R = "R";
    public static final String N = "N";
    public static final String D = "D";
    public static final String M = "M";
    public static final String[] GEARS = {P, R, N, D, M};
    /** 候选档位需连续保持的时长（与 power-probe 界面 gear_candidate 的 1s 保持一致）。 */
    public static final long HOLD_MS = 1000L;

    /** 一次 offer() 的结果。 */
    public static final class Step {
        public final String stable;      // 稳定档位字母；UNKNOWN 表示无有效档位
        public final String candidate;   // 当前候选档位字母
        public final boolean baseline;   // 首次建立档位基线
        public final boolean changed;    // 稳定档位发生变化（含基线）
        public final String event;       // "GEAR_P" / "GEAR_R" / ... / null
        public final long heldMs;        // 候选连续保持时长

        Step(String stable, String candidate, boolean baseline, boolean changed,
             String event, long heldMs) {
            this.stable = stable;
            this.candidate = candidate;
            this.baseline = baseline;
            this.changed = changed;
            this.event = event;
            this.heldMs = heldMs;
        }
    }

    private String stable = UNKNOWN;
    private String candidate = UNKNOWN;
    private long candidateSince = 0L;

    public String stable() { return stable; }
    public String candidate() { return candidate; }

    public void reset() {
        stable = UNKNOWN;
        candidate = UNKNOWN;
        candidateSince = 0L;
    }

    /** 原始字符串 → 档位字母；非法值返回 UNKNOWN。 */
    public static String classify(String raw) {
        if (raw == null) return UNKNOWN;
        String s = raw.trim();
        if (s.length() == 0) return UNKNOWN;
        try {
            switch (Integer.parseInt(s)) {
                case 3: return P;
                case 4: return R;
                case 0: return N;
                case 2: return D;
                case 5: return M;
                default: return UNKNOWN;
            }
        } catch (NumberFormatException e) {
            return UNKNOWN;
        }
    }

    public static String zh(String gear) {
        if (P.equals(gear)) return "驻车";
        if (R.equals(gear)) return "倒挡";
        if (N.equals(gear)) return "空挡";
        if (D.equals(gear)) return "前进";
        if (M.equals(gear)) return "手动";
        return "无档位";
    }

    /**
     * 喂一次采样。
     * @param nowElapsedMs 单调时钟 ms
     * @param gearRaw      car.basic.gear_status 原始字符串
     * @param powerStable  PowerStateMachine 的稳定值（ON / OFF / UNKNOWN）
     */
    public Step offer(long nowElapsedMs, String gearRaw, int powerStable) {
        if (powerStable != PowerStateMachine.ON) {
            /* 下电/未知：复位，下次上电第一次稳定档位只建基线。 */
            stable = UNKNOWN;
            candidate = UNKNOWN;
            candidateSince = 0L;
            return new Step(UNKNOWN, UNKNOWN, false, false, null, 0L);
        }
        String g = classify(gearRaw);
        if (UNKNOWN.equals(g)) {
            candidate = UNKNOWN;
            candidateSince = 0L;
            return new Step(stable, UNKNOWN, false, false, null, 0L);
        }
        if (UNKNOWN.equals(stable)) {
            stable = g;
            candidate = g;
            candidateSince = nowElapsedMs;
            return new Step(stable, g, true, true, null, 0L);
        }
        if (g.equals(stable)) {
            candidate = g;
            candidateSince = nowElapsedMs;
            return new Step(stable, g, false, false, null, 0L);
        }
        if (!g.equals(candidate)) {
            candidate = g;
            candidateSince = nowElapsedMs;
            return new Step(stable, g, false, false, null, 0L);
        }
        long held = nowElapsedMs - candidateSince;
        if (held < HOLD_MS) {
            return new Step(stable, g, false, false, null, held);
        }
        stable = g;
        candidateSince = nowElapsedMs;
        return new Step(stable, g, false, true, "GEAR_" + g, held);
    }
}
