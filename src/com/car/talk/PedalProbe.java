package com.car.talk;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 油门开度探针（探索下一版 V8 声浪用）。
 *
 * 车机确认有标准 Vehicle HAL：car_service + GWM_AccelPedalPosn(0x216116b2)，
 * 只读、ON_CHANGE 上报、float 0~100。量产 user 版本禁止 shell 直接 dumpsys 属性，
 * 必须从 App 走 Car API。本类用反射调用（车机 Car 类在 boot-android.car.vdex，
 * 本地 SDK 无编译 stub）。
 *
 * 此车机 Car API 是老版本：createCar(Context, ServiceConnection) 异步绑定，
 * onServiceConnected 后才能 getCarManager("property")。绑定必须在主线程发起
 * （bindService 需要主线程 looper），读取放子线程。
 * 只做读取验证，不改任何现有功能、不接播放链。
 */
public final class PedalProbe {
    private static final String TAG = "PedalProbe";

    public static final int PROP_ACCEL = 0x216116b2;   // GWM_AccelPedalPosn 油门开度%
    public static final int PROP_RPM = 0x11600305;     // ENGINE_RPM
    public static final int PROP_SPEED = 0x11600207;   // PERF_VEHICLE_SPEED m/s
    public static final int PROP_GEAR = 0x11400401;    // CURRENT_GEAR

    private final Context ctx;
    private final CountDownLatch connected = new CountDownLatch(1);
    private Object car;
    private Object mgr;
    private Class<?> valueCls;

    public PedalProbe(Context ctx) { this.ctx = ctx; }

    /** 主线程调用：发起绑定；读取结果由子线程等回调后打日志 */
    public void start() {
        Log.w(TAG, "开始绑定 Car service…");
        try {
            Class<?> carCls = Class.forName("android.car.Car");
            Method create = null;
            for (Method m : carCls.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if ("createCar".equals(m.getName()) && pt.length == 2
                        && pt[1] == ServiceConnection.class) { create = m; break; }
            }
            if (create == null) { Log.w(TAG, "找不到 createCar"); return; }

            ServiceConnection conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    Log.w(TAG, "onServiceConnected " + name + " binder=" + service);
                    connected.countDown();
                }
                @Override public void onServiceDisconnected(ComponentName name) {
                    Log.w(TAG, "onServiceDisconnected " + name);
                }
            };
            car = create.invoke(null, ctx, conn);
            Log.w(TAG, "createCar 返回 " + (car == null ? "null" : "OK")
                    + "，等 onServiceConnected（主线程发起）");

            final Object carRef = car;
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        if (!connected.await(8, TimeUnit.SECONDS)) {
                            Log.w(TAG, "8 秒内未收到 onServiceConnected");
                            return;
                        }
                        readAll(carRef);
                    } catch (Throwable t) {
                        Log.w(TAG, "等待/读取异常 " + t, t);
                    }
                }
            }, "pedal-read").start();
        } catch (Throwable t) {
            Log.w(TAG, "start 异常 " + t, t);
        }
    }

    private void readAll(Object carRef) {
        StringBuilder sb = new StringBuilder("=== Car API 读取结果 ===\n");
        try {
            Class<?> carCls = Class.forName("android.car.Car");
            mgr = carCls.getMethod("getCarManager", String.class).invoke(carRef, "property");
            sb.append("propertyMgr=").append(mgr == null ? "null" : mgr.getClass().getName()).append("\n");
            if (mgr == null) { Log.w(TAG, sb.toString()); return; }
            valueCls = Class.forName("android.car.hardware.CarPropertyValue");
            read(PROP_ACCEL, "油门开度%", sb);
            read(PROP_RPM, "发动机转速", sb);
            read(PROP_SPEED, "车速m/s", sb);
            read(PROP_GEAR, "当前档位", sb);
        } catch (Throwable t) {
            sb.append("异常: ").append(t).append("\n");
        }
        Log.w(TAG, sb.toString());
    }

    private void read(int prop, String label, StringBuilder sb) {
        try {
            Method get = mgr.getClass().getMethod("getProperty", int.class, int.class);
            Object val = get.invoke(mgr, prop, 0);
            if (val == null) { sb.append(label).append("=null(属性不可用/无权限)\n"); return; }
            Object v = valueCls.getMethod("getValue").invoke(val);
            Object ts = valueCls.getMethod("getTimestamp").invoke(val);
            sb.append(String.format("%s=%s  时间戳=%s\n", label, v, ts));
        } catch (Throwable t) {
            sb.append(label).append("=读取失败 ").append(t).append("\n");
        }
    }

    public void disconnect() {
        if (car != null) {
            try { car.getClass().getMethod("disconnect").invoke(car); } catch (Throwable ignored) {}
            car = null; mgr = null;
        }
    }
}
