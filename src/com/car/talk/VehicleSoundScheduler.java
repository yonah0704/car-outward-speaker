package com.car.talk;

/**
 * 车辆音效调度器（纯 Java，主机 JVM 可直接单测）。
 *
 * 输入：{@link IgnitionEventRouter.Sample} + 通道是否忙 + 持久化的 pending 标记。
 * 输出：{@link Action}（NONE / PLAY_START / PLAY_STOP）。
 *
 * 规则（对应 2026-12-30 实车验证与方案 A+C）：
 *   1. 监视器运行中看到稳定 OFF→ON（POWER_ON）：进入「待触发」武装状态；
 *      随后升到 ON_IGNITED → PLAY_START（每个点火周期只播一次）。
 *   2. 监视器运行中看到稳定 ON→OFF（POWER_OFF）：置 pending_start_sound=true，
 *      并武装下一次点火；本次返回 PLAY_STOP（熄火音效）。
 *   3. 冷启动（fromBoot=true）：开机后第一次稳定读数决定是否补播——
 *      power_mode 稳定为 ON（2）且最终进入 ON_IGNITED → 补播 PLAY_START 并清 pending；
 *      power_mode 稳定为 OFF（0）→ 不补播、清 pending，等下一次真实上电。
 *   4. 用户手动打开 App（fromBoot=false）：启动即已在运行/熄火都不武装；
 *      之后真实的 OFF→ON→ON_IGNITED 仍会正常触发。
 *   5. 通道被 PTT / 手动播放占用：事件仍消耗（pending/武装状态照常更新），
 *      但本次不播，返回 NONE + reason="busy"，不排队不重试。
 *   6. 音效是否已绑定不归这里管：未绑定时 TalkHost 收到 PLAY_* 后静默跳过。
 */
public final class VehicleSoundScheduler {
    /** pending_start_sound 的持久化接口：Android 用 SharedPreferences，单测用内存。 */
    public interface PendingStore {
        boolean isPending();
        void setPending(boolean pending);
    }

    public static final String NONE = "NONE";
    public static final String PLAY_START = "PLAY_START";
    public static final String PLAY_STOP = "PLAY_STOP";
    public static final String PLAY_GEAR = "PLAY_GEAR";

    public static final class Action {
        public final String type;
        public final String reason;

        Action(String type, String reason) {
            this.type = type;
            this.reason = reason;
        }

        public boolean isPlay() {
            return PLAY_START.equals(type) || PLAY_STOP.equals(type) || PLAY_GEAR.equals(type);
        }

        @Override public String toString() { return type + (reason.length() == 0 ? "" : "(" + reason + ")"); }
    }

    private static final Action IDLE = new Action(NONE, "");
    private static final Action BUSY = new Action(NONE, "busy");
    private static final Action NOT_ARMED = new Action(NONE, "not_armed");

    private final PendingStore store;
    private boolean armed;
    /** 开机后第一次稳定读数还没看到 */
    private boolean bootSeqPending;
    /** 开机第一次稳定读数的 power_mode（ON/OFF），没看到前为 INVALID */
    private int bootPower = PowerStateMachine.INVALID;

    public VehicleSoundScheduler(PendingStore store, boolean fromBoot) {
        this.store = store;
        this.bootSeqPending = fromBoot;
        this.armed = !fromBoot && store.isPending();
    }

    public boolean armed() { return armed; }
    public boolean pending() { return store.isPending(); }

    /** 进程内状态被外部重置（如测试）时用；不碰持久化标记。 */
    public void rearm(boolean fromBoot) {
        bootSeqPending = fromBoot;
        bootPower = PowerStateMachine.INVALID;
        armed = !fromBoot && store.isPending();
    }

    public Action onSample(IgnitionEventRouter.Sample s, boolean channelBusy) {
        if (s == null) return IDLE;
        if ("POWER_OFF".equals(s.powerEvent)) {
            /* 熄火：先落 pending 标记再决定播不播，标记不能因为通道忙而丢。 */
            store.setPending(true);
            if (bootSeqPending) { bootSeqPending = false; bootPower = PowerStateMachine.OFF; armed = false; }
            else armed = true;
            return channelBusy ? BUSY : new Action(PLAY_STOP, "power_off");
        }
        if ("POWER_ON".equals(s.powerEvent)) {
            /* 运行中亲眼看到的真实上电边沿：武装，等 ON_IGNITED。 */
            armed = true;
            return IDLE;
        }
        if (bootSeqPending && s.powerStable != PowerStateMachine.UNKNOWN && s.ignition.length() > 0) {
            /* 开机后第一次稳定读数出来了：只有 ON 才可能补播；OFF 就清标记等下次上电。 */
            bootSeqPending = false;
            bootPower = s.powerStable;
            armed = (bootPower == PowerStateMachine.ON);
            if (!armed) store.setPending(false);
        }
        if (s.igniteOn) {
            if (!armed) return NOT_ARMED;
            armed = false;
            store.setPending(false);
            return channelBusy ? BUSY : new Action(PLAY_START, "ignite_on");
        }
        return IDLE;
    }

    /**
     * 档位音效：稳定档位变化（非基线）且该档位独立开关打开时触发。
     * 每个档位一个独立开关，由调用方从设置里读出 enabled 传入。
     * 通道忙时丢弃本次，不排队。
     */
    public Action onGear(GearStateMachine.Step step, boolean enabled, boolean channelBusy) {
        if (step == null || !step.changed || step.baseline) return IDLE;
        if (!enabled) return new Action(NONE, "gear_disabled");
        if (channelBusy) return BUSY;
        return new Action(PLAY_GEAR, "gear_" + step.stable);
    }
}
