package com.car.talk;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

/**
 * GwmAdapter 只读探针（安全版，绝不再 transact 任何 method code）。
 *
 * 探索结论（2026-11-29）：
 *   · com.gwm.app.media.service/.GwmAdapterService 绑定安全，但 getData(appKey,dataId)
 *     一律返回 "false" —— appKey 必须是服务端登记过的白名单（形如 包名_pid），
 *     普通 App 的 appKey 不在白名单，静默返回 false。
 *   · registerDataChangeListener 需要 SET_DATA/signature 权限，普通 App 被拒。
 *   · ServiceManager.getService("gwm_adapter_vehicle") + transact 会触发车机保护重启
 *     （实测两次），绝不能再碰。
 *   · 结论：普通签名 App 无法读取油门开度，AIDL 路线到此为止。
 *
 * 本类保留仅为记录，start() 只做 bind + 打印描述符，不做任何调用。
 */
public final class AdapterProbe {
    private static final String TAG = "AdapterProbe";
    public static final String ACTION = "gwm.android.intent.action.START_ADAPTER_SERVICE";
    public static final String DATA_ACCEL = "car.basic.acceleration_pedal_position";

    private final Context ctx;

    public AdapterProbe(Context ctx) { this.ctx = ctx; }

    public void start() {
        Intent intent = new Intent(ACTION);
        intent.setComponent(new ComponentName("com.gwm.app.media.service",
                "com.gwm.android.adapter.server.GwmAdapterService"));
        boolean ok = ctx.bindService(intent, new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                try { Log.w(TAG, "只读探查：描述符=" + service.getInterfaceDescriptor()); }
                catch (Throwable t) { Log.w(TAG, "只读探查失败 " + t); }
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        }, Context.BIND_AUTO_CREATE);
        Log.w(TAG, "安全只读探针 bindService 返回 " + ok + "（不做任何 transact）");
    }
}
