package com.car.talk;

/**
 * 点火两档状态机（纯 Java，可在主机 JVM 上直接单测）。
 *
 * 坦克 400 Hi4-T 是 PHEV（persist.vendor.gwm.cfg.fuel=4, electromotor.position=8），
 * CarBasicDataManager.getControlUnitType() 返回 1=HCU，所以 car.basic.driving_ready_state
 * 在固件里由 HCU 的 GWM_HCU_PowertrainSts 决定（getDrivingReadyStateForHCU: ==5 → "1"，对应
 * 常量 HCU_POWER_TRAIN_STS_RUN=5）；engine_state 只在发动机真正起动时才会到 1(CRANKING)/2(RUNNING)。
 *
 * 实车时间线（2026-12-30）：
 *   04:30:22.499  power_mode 0→2，engine_state=0，ready=0，之后 96 秒 ready 一直 0 → 只是「通电」
 *   04:32:02.627  power_mode 2→3（0.25s 回 2），02.886 ready 0→1 → 高压上电/READY
 *   04:32:06.415  engine_state 0→1；06.668 1→2 → 发动机运转（「通电并点火」）
 *   04:32:20.548  power_mode 2→0；20.549 engine 2→14；21.811 14→15
 *   04:52:23.115  power_mode 0→2，ready=0 → 通电；04:52:27.659 ready 0→1（power_mode 瞬时 3）→ 点火/READY，
 *                 engine_state 全程 0（发动机没起，hcu_power_train_state=5）
 *   04:52:32.693  ready 1→0、engine_state 0→15、power_mode→0 → 熄火
 *
 * 判据（两档真正分开）：
 *   OFF          power_mode 稳定值 0
 *   ON_ONLY      通电：power_mode 稳定值 2，且 ready!=1、engine_state!=2
 *   ON_IGNITED   通电并点火：power_mode 稳定值 2，且（driving_ready_state==1 连续 1s 或 engine_state==2 连续 1s）
 * 升档需 1s 去抖；ready 与 engine 都离开时立即降回 ON_ONLY（不等 1s）。
 * ready 比 engine_state 早 3.5s 出现（04:32:02.886 vs 06.415），所以 1s 去抖后点火状态在 ready 0→1
 * 后约 1 秒出现，而不是等发动机。
 */
public final class IgnitionStateMachine {
    public static final String UNKNOWN = "";
    public static final String OFF = "OFF";
    public static final String ON_ONLY = "ON_ONLY";
    public static final String ON_IGNITED = "ON_IGNITED";

    /** 点火信号（ready==1 或 engine_state==2）需连续保持时长才升为“通电并点火”。 */
    public static final long IGNITE_DEBOUNCE_MS = 1000L;

    private String state = UNKNOWN;
    private boolean igniteSeen = false;
    private long igniteSince = 0L;

    public String state() { return state; }
    public long igniteSince() { return igniteSince; }

    public void reset() {
        state = UNKNOWN;
        igniteSeen = false;
        igniteSince = 0L;
    }

    public String offer(long nowElapsed, int powerStable, String engineRaw, String readyRaw) {
        if (powerStable == PowerStateMachine.OFF) {
            igniteSeen = false;
            igniteSince = 0L;
            state = OFF;
            return state;
        }
        if (powerStable != PowerStateMachine.ON) {
            state = UNKNOWN;
            return state;
        }
        boolean engineRunning = "2".equals(trim(engineRaw));
        boolean ready = "1".equals(trim(readyRaw));
        boolean ignite = engineRunning || ready;
        if (!ignite) {
            igniteSeen = false;
            igniteSince = 0L;
            state = ON_ONLY;
            return state;
        }
        if (!igniteSeen) {
            igniteSeen = true;
            igniteSince = nowElapsed;
        }
        state = (nowElapsed - igniteSince >= IGNITE_DEBOUNCE_MS) ? ON_IGNITED : ON_ONLY;
        return state;
    }

    public static String zh(String state) {
        if (OFF.equals(state)) return "熄火 · 下电";
        if (ON_IGNITED.equals(state)) return "通电并点火";
        if (ON_ONLY.equals(state)) return "通电";
        return "等待有效读数";
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }
}
