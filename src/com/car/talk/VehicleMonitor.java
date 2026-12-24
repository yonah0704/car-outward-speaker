package com.car.talk;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * 车速 / 档位只读监视器（2026-12-24 实车定稿路线）。
 *
 * 本车 Car API 是定制版：Car.createCar() 回调不来，但直连
 * `Intent("android.car.ICar").setPackage("com.android.car")` 50ms 内拿到
 * `android.car.ICar`，其事务码 2 = getCarService("property") 返回
 * `android.car.hardware.property.ICarProperty`；再用系统自带的
 * `ICarProperty$Stub.asInterface()` 得到官方代理，getProperty 实车可读
 * SPEED=0.0 / GEAR=4（status=1）。
 *
 * 同时用动态代理 + 原生 Binder 注册 ICarPropertyEventListener 订阅 ON_CHANGE，
 * 并每 2 秒 getProperty 兜底（防止 HAL 缓存时间戳为 0 时不更新）。
 * 全部反射、全部异常静默降级：拿不到信号时 isAvailable()=false，
 * 喊话主链路完全不受影响，也无需任何 ADB。
 */
public final class VehicleMonitor {
    private static final String TAG = "VehicleMonitor";
    private static final String ICar_DESCRIPTOR = "android.car.ICar";
    private static final String LISTENER_DESCRIPTOR = "android.car.hardware.property.ICarPropertyEventListener";
    private static final int PROP_SPEED = 0x11600207;   // PERF_VEHICLE_SPEED m/s
    private static final int PROP_GEAR = 0x11400401;    // CURRENT_GEAR

    /** 静态缓存：任何线程可读，无需持锁 */
    private static volatile float speedMps = -1f;
    private static volatile int gear = -1;
    private static volatile long lastEventMs = 0L;
    private static volatile boolean bound = false;

    private final Context ctx;
    private Object propIface;
    private Object listenerProxy;
    private IBinder carBinder;
    private ServiceConnection conn;
    private boolean started;
    private Thread pollThread;
    private volatile boolean polling = true;

    public VehicleMonitor(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    public static float speedMps() { return speedMps; }
    public static float speedKmh() { return speedMps < 0 ? -1f : speedMps * 3.6f; }
    public static int gear() { return gear; }
    public static boolean isAvailable() { return bound && (speedMps >= 0 || gear >= 0); }
    /** 车机 GWM 档位：4=P（实车静止读数），3=D 或 2/1 视车型；仅 4 认作驻车 */
    public static boolean isParked() { return gear == 4; }
    public static long lastEventMs() { return lastEventMs; }

    /** 任意线程可调用，bindService 自动切主线程 */
    public void start() {
        if (started) return;
        started = true;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { doBind(); }
        });
    }

    private void doBind() {
        try {
            Intent i = new Intent(ICar_DESCRIPTOR).setPackage("com.android.car");
            conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    carBinder = service;
                    onCarConnected(service);
                }
                @Override public void onServiceDisconnected(ComponentName name) {
                    bound = false;
                    Log.w(TAG, "CarService 断开");
                }
            };
            bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            Log.w(TAG, "bindService 返回 " + bound);
        } catch (Throwable t) {
            Log.w(TAG, "start 异常 " + t);
        }
    }

    private void onCarConnected(IBinder car) {
        try {
            // ICar code=2 = getCarService(String) → ICarProperty
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            IBinder prop;
            try {
                d.writeInterfaceToken(ICar_DESCRIPTOR);
                d.writeString("property");
                car.transact(2, d, r, 0);
                r.readException();
                prop = r.readStrongBinder();
            } finally { d.recycle(); r.recycle(); }
            if (prop == null) { Log.w(TAG, "getCarService(property)=null"); return; }

            Class<?> stub = Class.forName("android.car.hardware.property.ICarProperty$Stub");
            propIface = stub.getMethod("asInterface", IBinder.class).invoke(null, prop);
            if (propIface == null) return;
            Log.w(TAG, "ICarProperty 已连接 " + propIface.getClass().getSimpleName());

            installListener();
            pollOnce();
            polling = true;
            pollThread = new Thread(new Runnable() {
                @Override public void run() {
                    while (polling) {
                        try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                        pollOnce();
                    }
                }
            }, "vehicle-poll");
            pollThread.setDaemon(true);
            pollThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "onCarConnected 异常 " + t);
        }
    }

    /** 动态代理 ICarPropertyEventListener + 原生 Binder 接收 onEvent(List) */
    private void installListener() {
        try {
            final Class<?> lcls = Class.forName(LISTENER_DESCRIPTOR);
            final Binder lb = new Binder() {
                @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws android.os.RemoteException {
                    if (code == 1) {
                        /* 本车 HAL 的 ON_CHANGE 包里 CarPropertyValue 的 className 为空，
                           官方 CREATOR 会 Class.forName("") 抛 NPE。事件本身只当「数据变了」
                           的信号，异步回读已验证可用的 getProperty，既实时又零解析风险。 */
                        new Thread(new Runnable() {
                            @Override public void run() { pollOnce(); }
                        }, "vehicle-event").start();
                        if (reply != null) reply.writeNoException();
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            InvocationHandler h = new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method m, Object[] args) {
                    String n = m.getName();
                    if ("asBinder".equals(n)) return lb;
                    if ("toString".equals(n)) return "VehicleMonitorListener";
                    if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                    if ("equals".equals(n)) return proxy == args[0];
                    return null;
                }
            };
            listenerProxy = Proxy.newProxyInstance(lcls.getClassLoader(),
                    new Class<?>[]{lcls, IInterface.class}, h);
            Method reg = propIface.getClass().getMethod("registerListener",
                    int.class, float.class, lcls, boolean.class);
            reg.invoke(propIface, PROP_SPEED, 0f, listenerProxy, true);
            reg.invoke(propIface, PROP_GEAR, 0f, listenerProxy, true);
            Log.w(TAG, "ON_CHANGE 监听已注册 SPEED/GEAR");
        } catch (Throwable t) {
            Log.w(TAG, "registerListener 失败（退回定时轮询） " + t);
        }
    }

    private void pollOnce() {
        Object p = propIface;
        if (p == null) return;
        try {
            Method get = p.getClass().getMethod("getProperty", int.class, int.class);
            Object sv = get.invoke(p, PROP_SPEED, 0);
            if (sv != null) {
                Object val = sv.getClass().getMethod("getValue").invoke(sv);
                if (val instanceof Number) apply(PROP_SPEED, ((Number) val).doubleValue());
            }
            Object gv = get.invoke(p, PROP_GEAR, 0);
            if (gv != null) {
                Object val = gv.getClass().getMethod("getValue").invoke(gv);
                if (val instanceof Number) apply(PROP_GEAR, ((Number) val).doubleValue());
            }
        } catch (Throwable t) {
            Log.w(TAG, "pollOnce 异常 " + t);
        }
    }

    private static void apply(int prop, double v) {
        if (prop == PROP_SPEED) speedMps = (float) v;
        else if (prop == PROP_GEAR) gear = (int) Math.round(v);
        else return;
        lastEventMs = System.currentTimeMillis();
    }

    public void stop() {
        polling = false;
        if (propIface != null && listenerProxy != null) {
            try {
                Class<?> lcls = Class.forName(LISTENER_DESCRIPTOR);
                Method unreg = propIface.getClass().getMethod("unregisterListener",
                        int.class, lcls);
                unreg.invoke(propIface, PROP_SPEED, listenerProxy);
                unreg.invoke(propIface, PROP_GEAR, listenerProxy);
            } catch (Throwable ignored) {}
        }
        if (conn != null) {
            try { ctx.unbindService(conn); } catch (Throwable ignored) {}
            conn = null;
        }
        started = false;
        bound = false;
    }
}
