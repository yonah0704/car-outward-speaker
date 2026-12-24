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
        bindDirect();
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

    /** 直连系统 CarService（绕开 Car.createCar 的封装）：dumpsys 显示其 action=android.car.ICar */
    private void bindDirect() {
        try {
            android.content.Intent i = new android.content.Intent("android.car.ICar");
            i.setPackage("com.android.car");
            boolean ok = ctx.bindService(i, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    String desc = "?";
                    try { desc = service.getInterfaceDescriptor(); } catch (Throwable ignored) { }
                    Log.w(TAG, "直连 onServiceConnected " + name + " descriptor=" + desc);
                    Log.w(TAG, "直连 ICar 已拿到，探测 getCarService 事务码");
                    probeICar(service);
                }
                @Override public void onServiceDisconnected(ComponentName name) {
                    Log.w(TAG, "直连 onServiceDisconnected " + name);
                }
            }, Context.BIND_AUTO_CREATE);
            Log.w(TAG, "直连 bindService 返回 " + ok);
        } catch (Throwable t) {
            Log.w(TAG, "直连 bind 异常 " + t);
        }
    }

    /** 只读探测：ICar.getCarService("property") 的事务码，再探 ICarProperty.getProperty */
    private void probeICar(android.os.IBinder car) {
        for (int code = 1; code <= 12; code++) {
            android.os.Parcel d = android.os.Parcel.obtain(), r = android.os.Parcel.obtain();
            try {
                d.writeInterfaceToken("android.car.ICar");
                d.writeString("property");
                car.transact(code, d, r, 0);
                r.readException();
                android.os.IBinder prop = r.readStrongBinder();
                String desc = prop == null ? "null" : prop.getInterfaceDescriptor();
                Log.w(TAG, "ICar code=" + code + " -> " + desc);
                if (prop != null && desc != null && desc.contains("ICarProperty")) {
                    probeAidl(prop);
                    return;
                }
            } catch (Throwable t) {
                Log.w(TAG, "ICar code=" + code + " err=" + t.getClass().getSimpleName()
                        + " " + String.valueOf(t.getMessage()));
            } finally { d.recycle(); r.recycle(); }
        }
    }

    /** 用系统自带的 ICarProperty.Stub.asInterface 走官方 AIDL 拆包，避免手工猜 Parcel */
    private void probeAidl(android.os.IBinder prop) {
        try {
            Class<?> stub = Class.forName("android.car.hardware.property.ICarProperty$Stub");
            Object iface = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, prop);
            Log.w(TAG, "AIDL asInterface=" + (iface == null ? "null" : iface.getClass().getName()));
            Method get = iface.getClass().getMethod("getProperty", int.class, int.class);
            int[] props = {PROP_SPEED, PROP_GEAR, PROP_ACCEL, PROP_RPM};
            String[] names = {"SPEED", "GEAR", "ACCEL", "RPM"};
            for (int p = 0; p < props.length; p++) {
                try {
                    Object val = get.invoke(iface, props[p], 0);
                    if (val == null) { Log.w(TAG, "AIDL PROP " + names[p] + "=null"); continue; }
                    Class<?> c = val.getClass();
                    Object v = c.getMethod("getValue").invoke(val);
                    int st = (Integer) c.getMethod("getStatus").invoke(val);
                    Object ts = c.getMethod("getTimestamp").invoke(val);
                    Log.w(TAG, "AIDL PROP " + names[p] + " value=" + v + " status=" + st + " ts=" + ts);
                } catch (Throwable t) {
                    Log.w(TAG, "AIDL PROP " + names[p] + " err="
                            + (t.getCause() != null ? t.getCause() : t));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "AIDL 建立失败 " + t);
        }
    }

    /** ICarProperty code=4 = getProperty(int,int) → CarPropertyValue（用官方 CREATOR 解析） */
    private void probeProp(android.os.IBinder prop) {
        int[] props = {PROP_SPEED, PROP_GEAR, PROP_ACCEL, PROP_RPM};
        String[] names = {"SPEED", "GEAR", "ACCEL", "RPM"};
        for (int p = 0; p < props.length; p++) {
            android.os.Parcel d = android.os.Parcel.obtain(), r = android.os.Parcel.obtain();
            try {
                d.writeInterfaceToken("android.car.hardware.property.ICarProperty");
                d.writeInt(props[p]);
                d.writeInt(0);
                prop.transact(4, d, r, 0);
                r.readException();
                if (p == 0) {
                    StringBuilder raw = new StringBuilder("PROP SPEED RAW:");
                    int rp = r.dataPosition();
                    for (int i = 0; i < 16 && r.dataAvail() >= 4; i++) {
                        int v = r.readInt();
                        raw.append(' ').append(i).append('=').append(v)
                           .append('/').append(String.format(java.util.Locale.US, "%.2f", Float.intBitsToFloat(v)));
                    }
                    r.setDataPosition(rp);
                    try { raw.append(" str=").append(r.readString()); } catch (Throwable ignored) {}
                    Log.w(TAG, raw.toString());
                }
                Class<?> c = Class.forName("android.car.hardware.CarPropertyValue");
                Object creator = c.getField("CREATOR").get(null);
                Object val = creator.getClass().getMethod("createFromParcel",
                        android.os.Parcel.class).invoke(creator, r);
                Object v = c.getMethod("getValue").invoke(val);
                int st = (Integer) c.getMethod("getStatus").invoke(val);
                Log.w(TAG, "PROP " + names[p] + " value=" + v + " ("
                        + (v == null ? "null" : v.getClass().getSimpleName()) + ") status=" + st);
            } catch (Throwable t) {
                Log.w(TAG, "PROP " + names[p] + " err="
                        + (t.getCause() != null ? t.getCause() : t));
            } finally { d.recycle(); r.recycle(); }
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
