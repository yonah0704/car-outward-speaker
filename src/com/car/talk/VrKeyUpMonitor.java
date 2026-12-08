package com.car.talk;

import android.content.Context;
import android.util.Log;

/**
 * 方向盘语音键「松开」监视器（2026-12-05 实车定稿）。
 *
 * 背景：系统对 keyCode=1005 只发一次 vr://long_press 广播（长按 500ms 阈值），
 * 松开(action=3)只走车辆数据总线，没有广播可收；AIDL 订阅数据总线实测会触发
 * 系统保护、导致车机自动重启（VrKeyReleaseWatcher 因此被删）。
 *
 * 突破（2026-12-05 logcat 实测）：InputService 每次按键状态变化都会打一行——
 *   InputService: setData keyCode = 1005, action = 0   ← 按下
 *   InputService: setData keyCode = 1005, action = 2   ← 按住中(每 ~80ms 重复)
 *   InputService: setData keyCode = 1005, action = 3   ← 松开
 *
 * 因此本类常驻一条「本车 adb logcat -s InputService」流（shell 身份读 logcat
 * 不需要任何特殊权限），逐行解析，看到 action = 3 且正在喊话 → 立即收尾，
 * 实现「按住说话 · 松手结束」的真 PTT。
 *
 * 线程生命周期（2026-12-05 定稿）：用代次号 gen 而不是共享布尔 running——
 * 旧版 stop/start 循环会把退出中的旧线程「复活」，实测进程里攒出 3 条
 * VrKeyUpMonitor 线程、3 条并发 logcat 流。每个线程只认自己的代次，
 * stop() 递增代次 + 关当前流，旧线程最多 1 秒内自然退出。
 *
 * 重连策略：流被设备关（正常结束）→ 300ms 快速重连（空窗期间松手会漏，
 * 有 60 秒硬超时兜底）；一般异常 → 3 秒；授权类失败（本 ROM 授权不持久化，
 * 每条新连接都弹框）→ 60 秒，绝不密集重连造成弹窗风暴。
 *
 * 其它鲁棒性：logcat 建流会先吐一段历史缓冲，用行内时间戳过滤（与本机
 * 时钟差 >5 秒 = 回放，丢弃），绝不拿旧 action=3 误杀进行中的喊话。
 */
public final class VrKeyUpMonitor {
    private static final String TAG = "VrKeyUp";
    private static final Object LOCK = new Object();
    private static int gen;
    /** 监视流是否在线（logcat 流活着且在消费）——页面/喊话入口据此判断
     *  「松手结束」能力是否可用， offline 时必须预警，不能让用户靠
     *  「松手没反应」才发现监视器挂了。 */
    private static volatile boolean online;
    /** 所有活着的监视流：代次递增时全部强制关闭，旧线程才能从 pump 里醒来退出
     *  （gen 校验只在流循环间隙生效，活流永不结束，只靠 gen 挡不住旧线程）。 */
    private static final java.util.Set<LocalAdb.StreamConn> LIVE =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<LocalAdb.StreamConn>());

    private VrKeyUpMonitor() { }

    /**
     * USB 调试是否开着。没开时 adbd 根本不在监听，连上去只会白等 + 触发
     * 「允许USB调试」授权框（本 ROM 授权不持久化，一次连接弹一次）。
     *
     * 2026-12-08 车友反馈：别的车机重启后 USB 调试会被关掉，导致「松开」
     * 永远拿不到、每次喊话都要等 60 秒。现在没开 adb 就干脆不连，
     * 松开交给 BallTalk 的「静音 1.6 秒自动收尾」兜底。
     */
    private static boolean adbEnabled(Context ctx) {
        try {
            return android.provider.Settings.Global.getInt(ctx.getContentResolver(),
                    android.provider.Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (Throwable t) {
            return true;            // 读不到就按原逻辑尝试，不把功能直接挡死
        }
    }

    public static void start(Context ctx) {
        synchronized (LOCK) {
            /* 已在线或正在等授权就不要重建连接：本 ROM 每建一次连接弹一次框 */
            if (online || LocalAdb.isAuthPending()) {
                Log.w(TAG, "监视器已在线/等授权，跳过重复启动");
                return;
            }
            if (!adbEnabled(ctx)) {
                Log.w(TAG, "USB 调试未开启 → 不连 adb，松开改用「静音 1.6 秒自动收尾」");
                return;
            }
            gen++;
            closeAll();
            final int myGen = gen;
            final Context app = ctx.getApplicationContext();
            Thread t = new Thread(new Runnable() {
                @Override public void run() { loop(app, myGen); }
            }, "VrKeyUpMonitor");
            t.setDaemon(true);
            t.start();
            Log.w(TAG, "松开监视器已启动 gen=" + myGen + "（按住说话 · 松手结束）");
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            gen++;                       // 让所有旧线程退出
            closeAll();
            Log.w(TAG, "松开监视器已停止");
        }
    }

    private static void closeAll() {
        synchronized (LIVE) {
            /* c.close() 的回调会从 LIVE 里删自己：直接 for-each 会
               ConcurrentModificationException（实车长按方向盘闪退的根因）。
               先复制快照再逐个关。 */
            java.util.List<LocalAdb.StreamConn> snap =
                    new java.util.ArrayList<LocalAdb.StreamConn>(LIVE);
            for (LocalAdb.StreamConn c : snap) c.close();
            LIVE.clear();
        }
        online = false;
    }

    /** 监视流当前是否在线（松手能否即时结束） */
    public static boolean isOnline() { return online; }

    /**
     * 页面显示用的三态：online=在线；auth=已弹授权框正在等用户点「允许」；
     * offline=连不上/退避中。旧版只有在线/离线，用户点了允许后仍被显示成
     * 「离线」且误以为功能坏了（2026-12-07 车友反馈）。
     */
    public static String status() {
        if (online) return "online";
        return LocalAdb.isAuthPending() ? "auth" : "offline";
    }

    private static void loop(Context app, int myGen) {
        long sleepMs = 300;
        while (true) {
            synchronized (LOCK) { if (gen != myGen) return; }
            LocalAdb.StreamConn c = null;
            try {
                c = LocalAdb.stream(app, "logcat -s InputService");
                LIVE.add(c);
                online = true;
                c.pump(new LocalAdb.LineSink() {
                    @Override public void onLine(String line) {
                        if (!fresh(line)) return;          // 历史回放，丢弃
                        if (!line.contains("keyCode = 1005")) return;
                        if (!line.contains("action = 3")) return;
                        Log.w(TAG, "收到松开事件: " + line.trim());
                        VrKeyReceiver.onKeyUp();
                    }
                });
                // pump 正常返回 = 设备关流。300ms 快速重连（松手监视不留长空窗）
                sleepMs = 300;
                Log.w(TAG, "logcat 流被设备关闭，300ms 后重连");
            } catch (Throwable e) {
                String msg = e.getMessage();
                // 授权类失败（等屏幕「允许USB调试」没点/退避中）→ 等 60 秒再连，
                // 本 ROM 授权不持久化，每条新连接都要弹框，密集重连＝弹窗风暴
                sleepMs = (msg != null && msg.contains("授权")) ? 60_000 : 3000;
                Log.w(TAG, "logcat 流异常(" + sleepMs / 1000 + "s 后重连): " + e);
            } finally {
                if (c != null) { c.close(); LIVE.remove(c); }
                /* 流一结束就算离线（哪怕新流 300ms 后就建好）——不能让
                   UI 继续显示「在线 · 松手即停」骗用户。 */
                online = false;
            }
            synchronized (LOCK) { if (gen != myGen) return; }
            try { Thread.sleep(sleepMs); } catch (InterruptedException ie) { return; }
        }
    }

    /**
     * 只认「新鲜」的行。logcat 不带 -d 也会先吐一段缓冲（实测建流后 1~3 秒
     * 才到，纯按到达时间开 800ms 窗口挡不住），所以解析行首内嵌时间戳
     * `12-05 17:16:27.990 …`，与本机时钟比：当天毫秒差 0~5 秒才算实时事件。
     * 解析失败也当回放丢弃——宁可漏一次松手（60 秒兜底会收尾），不误杀进行中的喊话。
     */
    private static boolean fresh(String line) {
        try {
            int hh = Integer.parseInt(line.substring(6, 8));
            int mm = Integer.parseInt(line.substring(9, 11));
            int ss = Integer.parseInt(line.substring(12, 14));
            int ms = Integer.parseInt(line.substring(15, 18));
            java.util.Calendar now = java.util.Calendar.getInstance();
            long nowMs = ((now.get(java.util.Calendar.HOUR_OF_DAY) * 60L
                    + now.get(java.util.Calendar.MINUTE)) * 60
                    + now.get(java.util.Calendar.SECOND)) * 1000
                    + now.get(java.util.Calendar.MILLISECOND);
            long lineMs = ((hh * 60L + mm) * 60 + ss) * 1000 + ms;
            long d = nowMs - lineMs;
            return d >= 0 && d < 5000;
        } catch (Throwable t) {
            return false;
        }
    }
}
