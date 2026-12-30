package com.car.talk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 车辆音效后台服务：开机后即使没开「悬浮球自启」、也没进界面，也要让电源监视器活着。
 *
 * 只做两件事：
 *   1. 拿到进程级 {@link TalkHost}（无界面构造，负责 QNX 播放与设置读取）；
 *   2. 把 {@link VehicleSoundMonitor} 的监听器接到这个 TalkHost 上并启动（fromBoot=true）。
 *
 * 由 BootReceiver 在 vs_enabled=true 时用 startForegroundService 拉起；
 * 前台通知用 MIN 重要度，状态栏不显示图标（与悬浮球同一套做法）。
 */
public class VehicleSoundService extends Service {
    private static final String TAG = "VehicleSoundSvc";
    private static final String CHANNEL = "cartalk_vehicle_sound";
    private static final int NOTIFY_ID = 20261231;

    /** 进程内无界面 TalkHost（Activity 不在时由这里持有）。 */
    private static volatile TalkHost headlessHost;

    public static TalkHost headless(Context ctx) {
        TalkHost h = TalkHost.CURRENT;
        if (h == null) {
            /* 只做车辆音效的常驻宿主：不再顺手拉起悬浮球（除非设置里 ball=true 且由
               TalkHost 正常恢复逻辑处理——这里显式传 false，保证纯开机车辆音效不弹球）。 */
            h = new TalkHost(ctx.getApplicationContext(), false);
            headlessHost = h;
        }
        return h;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        startForegroundCompat();
    }

    private void startForegroundCompat() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "车辆音效", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_ball_mic)
                    .setContentTitle("车辆音效")
                    .setContentText("正在监听车辆电源状态")
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setPriority(Notification.PRIORITY_MIN)
                    .build();
            startForeground(NOTIFY_ID, n);
        } catch (Throwable t) {
            Log.w(TAG, "前台通知登记失败: " + t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean fromBoot = intent != null && intent.getBooleanExtra("from_boot", false);
        SharedPreferences sp = getSharedPreferences(VehicleSoundMonitor.PREFS, MODE_PRIVATE);
        if (!sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false)) {
            Log.w(TAG, "vs_enabled=false，服务退出");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            TalkHost h = headless(this);
            VehicleSoundMonitor.get(this, h).start(fromBoot);
            h.preloadVehicleSounds();
            Log.w(TAG, "车辆音效服务运行中 fromBoot=" + fromBoot);
        } catch (Throwable t) {
            Log.w(TAG, "启动监视失败: " + t);
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        super.onDestroy();
        VehicleSoundMonitor m = VehicleSoundMonitor.peek();
        if (m != null) m.stop();
        Log.w(TAG, "车辆音效服务停止");
    }

    /** 由设置开关调用：开=拉起本服务，关=停服务并停监视器。 */
    public static void sync(Context ctx, boolean on) {
        try {
            Intent it = new Intent(ctx, VehicleSoundService.class);
            if (on) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(it);
                else ctx.startService(it);
            } else {
                ctx.stopService(it);
                VehicleSoundMonitor m = VehicleSoundMonitor.peek();
                if (m != null) m.stop();
            }
        } catch (Throwable t) {
            Log.w(TAG, "sync 失败: " + t);
        }
    }
}
