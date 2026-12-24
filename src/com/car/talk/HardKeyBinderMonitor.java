package com.car.talk;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * 方向盘语音键「吞键 + 起喊 + 松手收尾」—— Binder 直连版（2026-12-24 实车定稿）。
 *
 * 车厂 com.gwm.app.systemservices 的 HardKeyService 是 exported=true 且无
 * android:permission，第三方 App 可直接 bind。从 GwmSystemServices.vdex 的
 * IHardKeyService$Stub.onTransact packed-switch 精确解出事务码：
 *
 *   1 = a(String pkg, int[] keyCodes, IHardKeyListener)   registerDefaultKeyListener
 *   6 = c(String pkg, ISceneKeyListener)                  registerSceneKeyListener
 *
 * 两条通道并行派发，实测（2026-12-24）：
 *   · code=1 的 IHardKeyListener.b(HardKeyEvent) 返回值「是否吞键」真实生效：
 *     返回 true 可挡住 ICCOA Carlink 唤起，也挡住 vr://long_press 广播；
 *     返回 false 放行，原车短按语音助手照常工作。
 *   · code=6 的 ISceneKeyListener 返回 1 不吞键，但能稳定收到每个事件（含
 *     按下 action=0 / 长按重复 action=2 / 长按松开 action=3）。
 *
 * HardKeyEvent 字段（Parcel，104B / 124B）：
 *   [flag=1, action, keyCode, sub=0, repeat]
 *   action: 0=按下 1=短按抬起 2=长按重复(每~80ms，约 500ms 后开始) 3=长按松开
 *   keyCode: 1005=语音键
 *
 * 策略（不依赖停用 Carlink、不依赖 ADB）：
 *   · code=6 收到 action=0（按下）→ 重新注册一次 code=1，夺回 default listener
 *     （原车语音助手在短按后会注册自己的 code=1 抢占，后注册覆盖先注册）。
 *   · code=1 收到 action=0/1 → 返回 false 放行，短按语音助手不受影响。
 *   · code=1 首次收到 action=2（长按成立）→ 起喊并返回 true 吞键。
 *   · code=1 收到 action=3 → 收尾并返回 true 吞键；code=6 的 action=3 也调
 *     同一幂等收尾，确保即使 code=1 被抢占也不会卡住。
 *   · 开关（vrkey_talk）关闭时只注册 code=6 且不吞键，完全不干预原车。
 *
 * 线程：bindService/注册必须在主线程；事件回调在 binder 线程池，起喊/收尾
 * 转主线程执行。代次号 gen 防多次 start/stop 累积连接，旧连接回调按 gen 丢弃。
 * 仅在 Binder 不可用时回退 VrKeyUpMonitor（老车机兼容）。
 */
public final class HardKeyBinderMonitor {
    private static final String TAG = "HardKeyBinder";
    private static final String PKG = "com.gwm.app.systemservices";
    private static final String SERVICE = "com.gwm.app.hardkey.server.HardKeyService";
    private static final String DESCRIPTOR = "com.gwm.app.hardkey.IHardKeyService";
    private static final String DEFAULT_DESCRIPTOR = "com.gwm.app.hardkey.IHardKeyListener";
    private static final int REG_CODE_DEFAULT = 1;
    private static final int REG_CODE_SCENE = 6;
    private static final int VR_KEY = 1005;
    private static final int READY_TIMEOUT_MS = 1500;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int gen;
    private static volatile boolean ready;
    private static volatile boolean swallowReady;
    private static volatile boolean binding;
    private static Context app;
    private static IBinder svc;
    private static Runnable fallback;
    private static boolean longPressStarted;

    private HardKeyBinderMonitor() { }

    /** Binder 通道是否已注册成功（页面状态显示用） */
    static boolean isReady() { return ready; }

    /** code=1 吞键通道是否已就绪 */
    static boolean isSwallowReady() { return swallowReady; }

    static void start(Context ctx) {
        final Context c = ctx.getApplicationContext();
        MAIN.post(new Runnable() {
            @Override public void run() { doStart(c); }
        });
    }

    private static void doStart(Context c) {
        synchronized (LOCK) {
            if (binding || ready) return;
            app = c;
            final int myGen = ++gen;
            binding = true;
            ready = false;
            swallowReady = false;
            Intent i = new Intent();
            i.setComponent(new ComponentName(PKG, SERVICE));
            boolean ok;
            try {
                ok = c.bindService(i, conn, Context.BIND_AUTO_CREATE);
            } catch (Throwable t) {
                Log.w(TAG, "bindService 异常: " + t);
                ok = false;
            }
            Log.w(TAG, "bindService → " + ok + " gen=" + myGen);
            if (!ok) {
                binding = false;
                fallbackToAdb(myGen);
                return;
            }
            fallback = new Runnable() {
                @Override public void run() {
                    synchronized (LOCK) {
                        if (myGen != gen || ready) return;
                        binding = false;
                        Log.w(TAG, READY_TIMEOUT_MS + "ms 未就绪 → 回退 ADB 松手监视");
                        fallbackToAdb(myGen);
                    }
                }
            };
            MAIN.postDelayed(fallback, READY_TIMEOUT_MS);
        }
    }

    static void stop() {
        MAIN.post(new Runnable() {
            @Override public void run() {
                synchronized (LOCK) {
                    gen++;
                    ready = false;
                    swallowReady = false;
                    longPressStarted = false;
                    binding = false;
                    if (fallback != null) { MAIN.removeCallbacks(fallback); fallback = null; }
                    if (svc != null && app != null) {
                        try { app.unbindService(conn); } catch (Throwable ignore) { }
                        svc = null;
                    }
                    VrKeyUpMonitor.stop();
                }
            }
        });
    }

    /** 回退到旧 ADB 监视（老车机 / Binder 不可用时） */
    private static void fallbackToAdb(int myGen) {
        if (myGen != gen) return;
        ready = false;
        swallowReady = false;
        Log.w(TAG, "回退 ADB 松手监视");
        if (app != null) VrKeyUpMonitor.start(app);
    }

    private static final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            synchronized (LOCK) {
                if (fallback != null) { MAIN.removeCallbacks(fallback); fallback = null; }
                svc = b;
                int myGen = gen;
                boolean okScene = registerScene(b, new SceneListener(myGen));
                boolean okDefault = VrKeyReceiver.isEnabled(app)
                        && registerDefault(b, new DefaultListener(myGen));
                binding = false;
                ready = okScene || okDefault;
                swallowReady = okDefault;
                if (ready) {
                    /* Binder 就绪：关掉可能已启的 ADB 流，避免本 ROM 每次新连接弹授权框 */
                    VrKeyUpMonitor.stop();
                    Log.w(TAG, "注册成功 → scene=" + okScene + " default(吞键)=" + okDefault
                            + "，无需 ADB");
                } else {
                    Log.w(TAG, "注册失败 → 回退 ADB");
                    fallbackToAdb(gen);
                }
            }
        }

        @Override public void onServiceDisconnected(ComponentName n) {
            synchronized (LOCK) {
                ready = false;
                swallowReady = false;
                svc = null;
                Log.w(TAG, "服务断开 → 回退 ADB");
                fallbackToAdb(gen);
            }
        }
    };

    private static boolean registerScene(IBinder svc, SceneListener l) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeString(l.tag());
            d.writeStrongBinder(l);
            svc.transact(REG_CODE_SCENE, d, r, 0);
            r.readException();
            Log.w(TAG, "transact code=" + REG_CODE_SCENE + " → ok(" + r.dataSize() + "B)");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "transact code=" + REG_CODE_SCENE + " 异常: " + t);
            return false;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static boolean registerDefault(IBinder svc, DefaultListener l) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeString(l.tag());
            d.writeIntArray(new int[]{VR_KEY});   // 只接管语音键
            d.writeStrongBinder(l);
            svc.transact(REG_CODE_DEFAULT, d, r, 0);
            r.readException();
            Log.w(TAG, "transact code=" + REG_CODE_DEFAULT + " → ok(" + r.dataSize() + "B)");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "transact code=" + REG_CODE_DEFAULT + " 异常: " + t);
            return false;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** 每次按下语音键时重新注册 code=1，抢回被原车语音助手覆盖的 default listener */
    private static void reclaimDefault(int myGen) {
        synchronized (LOCK) {
            if (myGen != gen || svc == null || app == null) return;
            if (!VrKeyReceiver.isEnabled(app)) return;
            try {
                boolean ok = registerDefault(svc, new DefaultListener(myGen));
                swallowReady = ok;
            } catch (Throwable t) {
                Log.w(TAG, "reclaimDefault 异常: " + t);
            }
        }
    }

    /** 从 Parcel 解出 [action, keyCode, repeat]；失败返回 null
     *  code=1 包：interfaceToken + [1, action, keyCode, sub, repeat]（104B）
     *  code=6 包：interfaceToken + "default" + [1, action, keyCode, sub, repeat]（124B） */
    private static int[] parseEvent(Parcel data, boolean scene) {
        try {
            data.setDataPosition(0);
            data.enforceInterface(scene
                    ? "com.gwm.app.hardkey.ISceneKeyListener" : DEFAULT_DESCRIPTOR);
            if (scene) data.readString();     // "default" 场景名，仅 code=6 有
            data.readInt();                   // 固定 1
            int action = data.readInt();
            int keyCode = data.readInt();
            data.readInt();                   // sub
            int repeat = data.readInt();
            return new int[]{action, keyCode, repeat};
        } catch (Throwable t) {
            return null;
        }
    }

    /** code=6：ISceneKeyListener，不吞键，负责松手收尾 + 按下时夺回 code=1 */
    private static final class SceneListener extends Binder {
        private final int myGen;
        SceneListener(int g) { myGen = g; }
        String tag() { return "cartalk.scene." + myGen; }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            int[] ev = parseEvent(data, true);
            if (ev != null) {
                Log.w(TAG, "scene action=" + ev[0] + " keyCode=" + ev[1] + " repeat=" + ev[2]);
                if (ev[1] == VR_KEY && myGen == gen) {
                    if (ev[0] == 0) {
                        longPressStarted = false;
                        reclaimDefault(myGen);
                    } else if (ev[0] == 3) {
                        Log.w(TAG, "Binder 收到语音键松开 → 结束喊话");
                        MAIN.post(new Runnable() {
                            @Override public void run() { VrKeyReceiver.onKeyUp(); }
                        });
                    }
                }
            }
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(0);           // false 放行，ISceneKeyListener 不吞键
            }
            return true;
        }
    }

    /** code=1：IHardKeyListener，返回值决定是否吞键；长按起喊 + 吞长按 */
    private static final class DefaultListener extends Binder {
        private final int myGen;
        DefaultListener(int g) { myGen = g; }
        String tag() { return "cartalk.default." + myGen; }

        @Override public String getInterfaceDescriptor() {
            return DEFAULT_DESCRIPTOR;
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            int[] ev = parseEvent(data, false);
            boolean eat = false;
            if (ev != null && ev[1] == VR_KEY && myGen == gen
                    && VrKeyReceiver.isEnabled(app)) {
                int action = ev[0];
                if (action == 0 || action == 1) {
                    longPressStarted = false;
                    /* 短按放行，原车语音助手照常工作 */
                } else if (action == 2) {
                    eat = true;              // 长按重复：吞掉，挡住 Carlink / 原车 VR
                    if (!longPressStarted) {
                        longPressStarted = true;
                        Log.w(TAG, "Binder 长按成立 → 起喊并吞键 repeat=" + ev[2]);
                        MAIN.post(new Runnable() {
                            @Override public void run() { VrKeyReceiver.startFromBinder(app); }
                        });
                    }
                } else if (action == 3) {
                    longPressStarted = false;
                    eat = true;              // 长按松开：吞掉并完成收尾
                    MAIN.post(new Runnable() {
                        @Override public void run() { VrKeyReceiver.onKeyUp(); }
                    });
                }
            }
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(eat ? 1 : 0);
            }
            return true;
        }
    }
}
