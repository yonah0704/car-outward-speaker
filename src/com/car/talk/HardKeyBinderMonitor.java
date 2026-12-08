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
 * 方向盘语音键「松开」监视器 —— Binder 直连版（2026-12-08 实车定稿）。
 *
 * 旧版 VrKeyUpMonitor 靠「本车 adb logcat -s InputService」抓 action=3 收尾，
 * 有三个死结：别的车机重启后 USB 调试被关、授权弹窗不持久化、拿不到只能等
 * 60 秒硬超时。车友实测每次喊话都卡满 60 秒。
 *
 * 突破（2026-12-08 实车探针）：车厂 com.gwm.app.systemservices 的
 * HardKeyService 是 exported=true 且无 android:permission，第三方 App 可直接
 * bind。bind 后 transact code=6（String tag + IBinder listener）注册成功，
 * 系统把每个硬键事件以 ISceneKeyListener 回调推回来。实测 Parcel 结构（124B）：
 *
 *   int  header (0x01410004)
 *   str  "com.gwm.app.hardkey.ISceneKeyListener"
 *   str  "default"
 *   int  [1, action, keyCode, 0, repeat]
 *        action: 0=按下 1=短按抬起 2=长按重复(每~80ms) 3=长按松开
 *        keyCode: 1005=语音键 / 1000,1001=常用键（返回键不走此通道）
 *
 * 因此收尾改为直接从本进程 Binder 回调拿 action=3，完全不碰 ADB：
 * 不重启失效、不弹授权、不等 60 秒。监听器返回 false（放行），不吞键，
 * 系统照常发 vr://long_press 广播 → 起喊链路不受影响。
 *
 * 只在按住 PTT 期间 bind（与旧 ADB 监视同样的时机）；bind/注册失败或 1.5 秒
 * 未就绪才回退 VrKeyUpMonitor（老车机兼容）。两条监视都调 VrKeyReceiver.onKeyUp()，
 * 后者幂等（CURRENT==null 直接返回），不会重复收尾。
 *
 * 线程：bindService 必须在主线程（ServiceConnection 回调在主线程），故 start/stop
 * 都 post 到主线程；回调在 binder 线程池，转主线程再调 onKeyUp。
 * 代次号 gen 防多次 start/stop 累积连接，旧连接回调按 gen 丢弃。
 */
public final class HardKeyBinderMonitor {
    private static final String TAG = "HardKeyBinder";
    private static final String PKG = "com.gwm.app.systemservices";
    private static final String SERVICE = "com.gwm.app.hardkey.server.HardKeyService";
    private static final String DESCRIPTOR = "com.gwm.app.hardkey.IHardKeyService";
    /** 实测唯一收到 ISceneKeyListener 回调的事务码（2/4/7 注册 ok 但不回调） */
    private static final int REG_CODE = 6;
    private static final int READY_TIMEOUT_MS = 1500;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int gen;
    private static volatile boolean ready;
    private static volatile boolean binding;
    private static Context app;
    private static IBinder svc;
    private static Runnable fallback;

    private HardKeyBinderMonitor() { }

    /** Binder 通道是否已注册成功（页面状态显示用） */
    static boolean isReady() { return ready; }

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
        Log.w(TAG, "回退 ADB 松手监视");
        if (app != null) VrKeyUpMonitor.start(app);
    }

    private static final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            synchronized (LOCK) {
                if (fallback != null) { MAIN.removeCallbacks(fallback); fallback = null; }
                svc = b;
                Listener l = new Listener(gen);
                boolean ok = register(b, l);
                binding = false;
                ready = ok;
                if (ok) {
                    /* Binder 就绪：关掉可能已启的 ADB 流，避免本 ROM 每次新连接弹授权框 */
                    VrKeyUpMonitor.stop();
                    Log.w(TAG, "注册成功 → 松手走 Binder，无需 ADB");
                } else {
                    Log.w(TAG, "注册失败 → 回退 ADB");
                    fallbackToAdb(gen);
                }
            }
        }

        @Override public void onServiceDisconnected(ComponentName n) {
            synchronized (LOCK) {
                ready = false;
                svc = null;
                Log.w(TAG, "服务断开 → 回退 ADB");
                fallbackToAdb(gen);
            }
        }
    };

    private static boolean register(IBinder svc, Listener l) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeString(l.tag());
            d.writeStrongBinder(l);
            svc.transact(REG_CODE, d, r, 0);
            r.readException();
            Log.w(TAG, "transact code=" + REG_CODE + " → ok(" + r.dataSize() + "B)");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "transact 异常: " + t);
            return false;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** 系统推来的硬键事件监听器 */
    private static final class Listener extends Binder {
        private final int myGen;

        Listener(int g) { myGen = g; }

        String tag() { return "cartalk.binder." + myGen; }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            int keyCode = -1;
            int action = -1;
            try {
                data.setDataPosition(0);
                data.readInt();                    // header 0x01410004
                String iface = data.readString();  // ISceneKeyListener
                data.readString();                 // "default"
                data.readInt();                    // 固定 1
                action = data.readInt();
                keyCode = data.readInt();
                Log.w(TAG, "回调 " + iface + " action=" + action + " keyCode=" + keyCode);
            } catch (Throwable t) {
                Log.w(TAG, "解析 Parcel 失败: " + t);
            }
            /* keyCode=1005 语音键、action=3 长按松开 → 收尾（与短按抬起 action=1 区分）。
               起喊仍走系统广播 vr://long_press；ISceneKeyListener 的返回值实测
               不是吞键语义（2026-12-08：写 1 也没挡住 Carlink），所以一律放行 0，
               不干扰原车/其它监听。Carlink 由「一键停用」保证不抢长按。 */
            if (keyCode == 1005 && action == 3) {
                synchronized (LOCK) {
                    if (myGen != gen) return false;  // 旧代次迟到回调，丢弃
                }
                Log.w(TAG, "Binder 收到语音键松开 → 结束喊话");
                MAIN.post(new Runnable() {
                    @Override public void run() { VrKeyReceiver.onKeyUp(); }
                });
            }
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(0);                 // false 放行，不吞键
            }
            return true;
        }
    }
}
