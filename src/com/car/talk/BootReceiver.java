package com.car.talk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 开机自启：页面「系统与权限 → 开机自启」开关的落地点。
 *
 * 语义（2026-11-29 定稿）：开机后**只在桌面显示悬浮球**，不自动进入软件界面。
 * 用户要看界面/改设置时短按球即可；长按球直接喊话，不必先进 App。
 * 之前这里拉起 BoardActivity，开机就弹一整屏界面挡住桌面，已废弃。
 *
 * 悬浮球本身是 Service + WindowManager，不依赖 Activity 存活，
 * 所以这里只 startService(FloatBallService)，不碰任何 Activity。
 *
 * 注意：部分车机会在系统层拦截第三方自启，需在车机「应用启动管理」里放行；
 * 代码侧只能做到「收到 BOOT_COMPLETED 就起球」。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) return;

        /* 先把 USB 调试恢复回来（有的 ROM 每次重启都关掉它，方向盘「松开」
           全靠它）：没授 WRITE_SECURE_SETTINGS 时这里只是一行日志。 */
        AdbGuard.ensureAdbOn(ctx);

        SharedPreferences sp = ctx.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        /* 车辆音效：与悬浮球自启相互独立。vs_enabled 开着就拉起车辆音效前台服务，
           由它启动进程级监视器并在 FIRST_READ 后补播启动音效（方案 A+C）。 */
        if (sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false)) {
            try {
                Intent vs = new Intent(ctx, VehicleSoundService.class);
                vs.putExtra("from_boot", true);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(vs);
                else ctx.startService(vs);
                Log.w(TAG, "开机自启：已启动车辆音效服务（from_boot=true）");
            } catch (Throwable t) {
                Log.w(TAG, "开机启动车辆音效服务失败: " + t);
            }
        }
        if (!sp.getBoolean("autostart", false)) {
            Log.w(TAG, "开机自启未开启，跳过");
            return;
        }
        /* BOOT_COMPLETED 刚到时桌面/WindowManager 还在铺，立刻 addView 偶尔会失败；
           晚 1.5s 再起球，实测更稳。Handler 用的是主线程 Looper，Receiver 返回后仍有效。 */
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                startBall(ctx.getApplicationContext());
            }
        }, 1500);
    }

    private static void startBall(Context ctx) {
        if (!FloatBallService.canDraw(ctx)) {
            Log.w(TAG, "开机起球跳过：缺少 SYSTEM_ALERT_WINDOW（appop 未授权）");
            return;
        }
        try {
            Intent it = new Intent(ctx, FloatBallService.class);
            it.putExtra("boot_fg", true);
            /* API26+ 后台 startService 会被系统拒；开机自启只能用 startForegroundService，
               服务侧立刻 startForeground 一条 MIN 静默通知（状态栏不显示图标）。 */
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(it);
            else ctx.startService(it);
            Log.w(TAG, "开机自启：已启动悬浮球（不进界面）");
        } catch (Throwable t) {
            Log.w(TAG, "开机起球失败: " + t);
        }
    }
}
