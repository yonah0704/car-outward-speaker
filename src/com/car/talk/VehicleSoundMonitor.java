package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

/**
 * 车辆电源 / 点火监视器：把 power-probe 验证过的只读链路搬进主 App，并驱动车辆音效。
 *
 * 每 250ms 读三个 key（全部经 com.beantechs.adapterservice 事务码 3 getData，只读、零权限）：
 *   car.basic.power_mode           主信号（0=OFF，2=ON，3=瞬时过渡）
 *   car.basic.engine_state         发动机（2=RUNNING）
 *   car.basic.driving_ready_state  READY（1=就绪，PHEV 走 HCU 分支）
 * 采样 → {@link IgnitionEventRouter} → {@link VehicleSoundScheduler} → 回调 Listener。
 *
 * 不依赖 Activity：进程里只要有 TalkHost（Activity 或 VehicleSoundService）就能跑。
 * 连不上 adapterservice 时每 2s 重试，不崩溃、不阻塞；拿不到信号的车上静默降级。
 */
public final class VehicleSoundMonitor {
    private static final String TAG = "VehicleSound";
    public static final String PREFS = "cartalk";
    public static final String K_ENABLED = "vs_enabled";
    public static final String K_START_ID = "vs_start_id";
    public static final String K_STOP_ID = "vs_stop_id";
    /** 档位音效：每个档位独立的音效 id 与独立开关（vs_gear_p_id / vs_gear_p_on ...）。 */
    public static final String K_GEAR_PREFIX = "vs_gear_";
    public static final String K_GEAR_ID_SUFFIX = "_id";
    public static final String K_GEAR_ON_SUFFIX = "_on";
    /** R 档循环播放开关（vs_gear_r_loop）；只有总开关、R 档开关、循环开关都开且已绑定时才循环。 */
    public static final String K_GEAR_LOOP_SUFFIX = "_loop";
    public static final String K_PENDING = "pending_start_sound";
    public static final String K_FROM_BOOT = "vs_from_boot";

    public static final String KEY_POWER = "car.basic.power_mode";
    public static final String KEY_ENGINE = "car.basic.engine_state";
    public static final String KEY_READY = "car.basic.driving_ready_state";
    public static final String KEY_GEAR = "car.basic.gear_status";

    public static final long POLL_MS = 250L;
    private static final long RETRY_MS = 2000L;

    public interface Listener {
        void onVehicleSoundAction(String actionType, String reason);
        void onVehicleState(String ignition, int powerStable, String engineRaw, String readyRaw);
    }

    /** 档位音效设置键名：P/R/N/D/M → vs_gear_p_id / vs_gear_p_on ... */
    public static String gearIdKey(String gear) {
        return K_GEAR_PREFIX + gear.toLowerCase(java.util.Locale.US) + K_GEAR_ID_SUFFIX;
    }
    public static String gearOnKey(String gear) {
        return K_GEAR_PREFIX + gear.toLowerCase(java.util.Locale.US) + K_GEAR_ON_SUFFIX;
    }
    public static String gearLoopKey(String gear) {
        return K_GEAR_PREFIX + gear.toLowerCase(java.util.Locale.US) + K_GEAR_LOOP_SUFFIX;
    }

    /** TalkHost 实现这个接口，让监视器在采样线程里问「通道现在能不能播」。 */
    public interface BusyQuery {
        boolean isChannelBusy();
    }

    private static VehicleSoundMonitor instance;

    private final Context app;
    private final SharedPreferences sp;
    private final PlatformAdapterClient client = new PlatformAdapterClient();
    private volatile Listener listener;
    private IgnitionEventRouter router = new IgnitionEventRouter();
    private GearStateMachine gearMachine = new GearStateMachine();
    private VehicleSoundScheduler scheduler;
    private volatile boolean running;
    private Thread thread;
    private volatile String lastIgnition = "";
    private volatile int lastPowerStable = PowerStateMachine.UNKNOWN;
    private volatile String lastEngine = "";
    private volatile String lastReady = "";
    private volatile String lastAction = "";
    private volatile String lastReason = "";
    private volatile String lastGear = "";
    private volatile String lastGearRaw = "";
    private volatile boolean lastRLoop = false;

    private VehicleSoundMonitor(Context ctx) {
        this.app = ctx.getApplicationContext();
        this.sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 进程内单例；Activity 与 VehicleSoundService 共用同一个监视器，避免两条轮询线程。 */
    public static synchronized VehicleSoundMonitor get(Context ctx, Listener l) {
        if (instance == null) instance = new VehicleSoundMonitor(ctx);
        if (l != null) instance.listener = l;
        return instance;
    }

    public static synchronized VehicleSoundMonitor peek() { return instance; }

    public void setListener(Listener l) { this.listener = l; }

    public synchronized void start(boolean fromBoot) {
        if (running) return;
        if (!sp.getBoolean(K_ENABLED, false)) {
            Log.w(TAG, "监视未启动：vs_enabled=false");
            return;
        }
        running = true;
        lastRLoop = false;
        router = new IgnitionEventRouter();
        gearMachine = new GearStateMachine();
        scheduler = new VehicleSoundScheduler(new VehicleSoundScheduler.PendingStore() {
            @Override public boolean isPending() { return sp.getBoolean(K_PENDING, false); }
            @Override public void setPending(boolean pending) { sp.edit().putBoolean(K_PENDING, pending).apply(); }
        }, fromBoot);
        if (fromBoot) sp.edit().putBoolean(K_FROM_BOOT, false).apply();
        final boolean boot = fromBoot;
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(boot); }
        }, "vehicle-sound-monitor");
        thread.setDaemon(true);
        thread.start();
        Log.w(TAG, "监视启动 fromBoot=" + boot + " pending=" + sp.getBoolean(K_PENDING, false));
    }

    public synchronized void stop() {
        running = false;
        if (thread != null) { thread.interrupt(); thread = null; }
        client.disconnect();
        /* 监视停止时若正处于 R 档循环，立即通知停止（循环线程不可无人看管）。 */
        if (lastRLoop) {
            lastRLoop = false;
            Listener l = listener;
            if (l != null) {
                try { l.onVehicleSoundAction("LOOP_R_STOP", "monitor_stop"); }
                catch (Throwable ignore) { }
            }
        }
        Log.w(TAG, "监视停止");
    }

    public boolean isRunning() { return running; }
    public String lastIgnition() { return lastIgnition; }
    public int lastPowerStable() { return lastPowerStable; }
    public String lastEngine() { return lastEngine; }
    public String lastReady() { return lastReady; }
    public String lastAction() { return lastAction; }
    public String lastReason() { return lastReason; }
    public String lastGear() { return lastGear; }
    public String lastGearRaw() { return lastGearRaw; }
    public boolean isRLoop() { return lastRLoop; }
    public boolean pending() { return sp.getBoolean(K_PENDING, false); }

    private void notifyStopGear(String gear, Listener l) {
        lastAction = "STOP_GEAR";
        lastReason = "gear_" + gear;
        Log.w(TAG, "ACTION STOP_GEAR gear=" + gear);
        if (l != null) {
            try { l.onVehicleSoundAction("STOP_GEAR", "gear_" + gear); }
            catch (Throwable t) { Log.w(TAG, "listener 异常: " + t); }
        }
    }

    private void loop(boolean fromBoot) {
        long t0 = SystemClock.elapsedRealtime();
        boolean connected = false;
        long lastConnectTry = 0L;
        while (running) {
            long now = SystemClock.elapsedRealtime();
            if (!connected && now - lastConnectTry >= RETRY_MS) {
                lastConnectTry = now;
                connected = client.connect();
                if (!connected) Log.w(TAG, "连接 adapterservice 失败: " + client.lastConnectError());
                else Log.w(TAG, "已连接 adapterservice desc=" + client.descriptor());
            }
            String pm = null, en = null, rd = null, gr = null;
            boolean allNull = true;
            if (connected && client.isConnected()) {
                try {
                    pm = client.getData(app.getPackageName(), KEY_POWER);
                    en = client.getData(app.getPackageName(), KEY_ENGINE);
                    rd = client.getData(app.getPackageName(), KEY_READY);
                    gr = client.getData(app.getPackageName(), KEY_GEAR);
                    allNull = pm == null && en == null && rd == null && gr == null;
                } catch (Throwable t) {
                    Log.w(TAG, "getData 异常: " + t);
                    client.disconnect();
                    connected = false;
                }
            }
            if (!allNull) {
                IgnitionEventRouter.Sample s = router.offer(now - t0, pm, en, rd);
                lastIgnition = s.ignition;
                lastPowerStable = s.powerStable;
                lastEngine = s.engineRaw;
                lastReady = s.readyRaw;
                if (s.firstRead || s.baseline || s.powerEvent != null || s.igniteOn) {
                    Log.w(TAG, "sample t=" + s.t + " pm=" + pm + " en=" + s.engineRaw + " rd=" + s.readyRaw
                            + " stable=" + PowerStateMachine.stableName(s.powerStable)
                            + " ign=" + s.ignition + (s.firstRead ? " FIRST_READ" : "")
                            + (s.powerEvent != null ? " " + s.powerEvent : "")
                            + (s.igniteOn ? " IGNITE_ON" : ""));
                }
                Listener l = listener;
                boolean busy = l instanceof BusyQuery && ((BusyQuery) l).isChannelBusy();
                VehicleSoundScheduler.Action a = scheduler.onSample(s, busy);
                if (!VehicleSoundScheduler.NONE.equals(a.type)) {
                    lastAction = a.type;
                    lastReason = a.reason;
                    Log.w(TAG, "ACTION " + a + " ign=" + s.ignition);
                    if (l != null) {
                        try { l.onVehicleSoundAction(a.type, a.reason); }
                        catch (Throwable t) { Log.w(TAG, "listener 异常: " + t); }
                    }
                }
                /* 档位音效：稳定档位变化（1s 去抖）且该档位独立开关打开时触发。 */
                GearStateMachine.Step gs = gearMachine.offer(now - t0, gr, s.powerStable);
                /* 先保存上一档位再更新：否则 prevGear 永远等于 gs.stable，退出档位停止事件永不触发。 */
                String prevGear = lastGear;
                lastGear = gs.stable;
                lastGearRaw = gr == null ? "" : gr;
                if (gs.changed && !gs.baseline) {
                    Log.w(TAG, "gear t=" + (now - t0) + " raw=" + gr + " stable=" + gs.stable
                            + " held=" + gs.heldMs + "ms");
                }
                /* 退出档位：停止正在播的档位音（含非循环模式的一次性 R 档音效）。 */
                if (gs.changed && !gs.baseline && prevGear.length() > 0 && !prevGear.equals(gs.stable)) {
                    notifyStopGear(prevGear, l);
                }
                if ("POWER_OFF".equals(s.powerEvent) && prevGear.length() > 0) {
                    notifyStopGear(prevGear, l);
                }
                /* R 档循环开关：总开关 + R 档开关 + 循环开关都开才循环；退出 R 档立即停。
                   这两件事是状态变化，不等 gs.changed（档位稳定后开关可能在设置里被改）。 */
                boolean rLoop = sp.getBoolean(K_ENABLED, false)
                        && "R".equals(gs.stable)
                        && sp.getBoolean(gearOnKey("R"), false)
                        && sp.getBoolean(gearLoopKey("R"), false);
                if (rLoop != lastRLoop) {
                    lastRLoop = rLoop;
                    lastAction = rLoop ? "LOOP_R_START" : "LOOP_R_STOP";
                    lastReason = rLoop ? "r_loop_on" : "r_loop_off";
                    Log.w(TAG, "ACTION " + lastAction + " gear=" + gs.stable);
                    if (l != null) {
                        try { l.onVehicleSoundAction(lastAction, lastReason); }
                        catch (Throwable t) { Log.w(TAG, "listener 异常: " + t); }
                    }
                }
                if (gs.changed && !gs.baseline) {
                    boolean gearOn = sp.getBoolean(gearOnKey(gs.stable), false);
                    if (!(rLoop && "R".equals(gs.stable))) {
                        VehicleSoundScheduler.Action ga = scheduler.onGear(gs, gearOn, busy);
                        if (!VehicleSoundScheduler.NONE.equals(ga.type)) {
                            lastAction = ga.type;
                            lastReason = ga.reason;
                            Log.w(TAG, "ACTION " + ga + " gear=" + gs.stable);
                            if (l != null) {
                                try { l.onVehicleSoundAction(ga.type, ga.reason); }
                                catch (Throwable t) { Log.w(TAG, "listener 异常: " + t); }
                            }
                        }
                    }
                }
                if (l != null) {
                    try { l.onVehicleState(s.ignition, s.powerStable, s.engineRaw, s.readyRaw); }
                    catch (Throwable ignore) { }
                }
            }
            try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { break; }
        }
    }
}
