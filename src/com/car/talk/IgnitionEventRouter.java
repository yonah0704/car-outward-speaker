package com.car.talk;

/**
 * 电源 / 点火 事件归一路由（纯 Java，主机 JVM 可直接单测）。
 *
 * 串起两张已在坦克 400 Hi4-T 上实车验证过的状态机（与 power-probe 1.0-probe.12 完全同参）：
 *   PowerStateMachine     每 250ms 的 car.basic.power_mode → 500ms 去抖后的稳定 0/2，首值只建基线
 *   IgnitionStateMachine  power_mode 稳定 2 且（driving_ready_state==1 或 engine_state==2）连续 1s
 *                         → ON_IGNITED（通电并点火）；只通电为 ON_ONLY
 *
 * 本类只做「一次采样 → 结构化事件」，不决定播不播、播什么。
 * 是否出声由 {@link VehicleSoundScheduler} 决定，播放由 TalkHost 负责。
 */
public final class IgnitionEventRouter {
    /** 一次采样后的结构化结果。 */
    public static final class Sample {
        public final long t;                 // 单调时钟 ms（相对监视器启动）
        public final boolean firstRead;      // 监视器启动后第一次读到有效 power_mode（0 或 2）
        public final int firstReadPower;     // PowerStateMachine.ON / OFF；非首读为 INVALID
        public final boolean baseline;       // 本次采样建立了电源状态基线
        public final String powerEvent;      // "POWER_ON" / "POWER_OFF" / null
        public final int powerStable;        // ON / OFF / UNKNOWN
        public final String ignition;        // OFF / ON_ONLY / ON_IGNITED / UNKNOWN("")
        public final boolean igniteOn;       // 本次采样从非 ON_IGNITED 升入 ON_IGNITED
        public final String engineRaw;
        public final String readyRaw;

        Sample(long t, boolean firstRead, int firstReadPower, boolean baseline, String powerEvent,
               int powerStable, String ignition, boolean igniteOn, String engineRaw, String readyRaw) {
            this.t = t;
            this.firstRead = firstRead;
            this.firstReadPower = firstReadPower;
            this.baseline = baseline;
            this.powerEvent = powerEvent;
            this.powerStable = powerStable;
            this.ignition = ignition;
            this.igniteOn = igniteOn;
            this.engineRaw = engineRaw;
            this.readyRaw = readyRaw;
        }
    }

    private final PowerStateMachine power = new PowerStateMachine();
    private final IgnitionStateMachine ignition = new IgnitionStateMachine();
    private boolean firstReadSeen = false;

    public void reset() {
        power.reset();
        ignition.reset();
        firstReadSeen = false;
    }

    public int powerStable() { return power.stable(); }
    public String ignitionState() { return ignition.state(); }

    /** 喂一次采样。powerRaw / engineRaw / readyRaw 都是 adapterservice getData 的原始字符串。 */
    public Sample offer(long nowElapsedMs, String powerRaw, String engineRaw, String readyRaw) {
        int raw = PowerStateMachine.classify(powerRaw);
        boolean first = false;
        int firstPower = PowerStateMachine.INVALID;
        if (!firstReadSeen && (raw == PowerStateMachine.ON || raw == PowerStateMachine.OFF)) {
            firstReadSeen = true;
            first = true;
            firstPower = raw;
        }
        PowerStateMachine.Step ps = power.offer(nowElapsedMs, raw);
        String prevIgn = ignition.state();
        String ign = ignition.offer(nowElapsedMs, power.stable(), engineRaw, readyRaw);
        boolean igniteOn = IgnitionStateMachine.ON_IGNITED.equals(ign)
                && !IgnitionStateMachine.ON_IGNITED.equals(prevIgn);
        return new Sample(nowElapsedMs, first, firstPower, ps.baseline, ps.event, power.stable(),
                ign, igniteOn, trim(engineRaw), trim(readyRaw));
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }
}
