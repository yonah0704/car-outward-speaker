package com.car.talk;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.lang.reflect.Method;

/**
 * 只读客户端：com.beantechs.adapterservice（IPlatformAdapter）的 getData。
 *
 * 2026-12-29 在坦克 400（noch_sa8155_v35_p02 / Android 9）实车验证：
 *   - 普通 App（untrusted_app，零权限、非系统签名）可直接拿到该 binder；
 *   - 事务码 3 = getData(String appKey, String dataId) -> String，appKey 传自己包名；
 *   - 只读服务端缓存值，不是直连 CAN；不调用任何写接口（事务码 8 是 setData，这里不碰）。
 *
 * 本类只做“取 binder + transact(3) + 读 reply”这一条路径。
 */
public final class PlatformAdapterClient {
    public static final String SERVICE = "com.beantechs.adapterservice";
    public static final String DESCRIPTOR = "com.beantechs.adapterservice.remote.IPlatformAdapter";
    public static final int TRANSACT_GET_DATA = 3;

    private static Method getServiceMethod;
    private IBinder binder;
    private String descriptor = "";
    private String lastConnectError = "";

    /** 取 ServiceManager.getService(SERVICE) 的 binder。失败返回 false，原因见 lastConnectError()。 */
    public boolean connect() {
        lastConnectError = "";
        try {
            if (getServiceMethod == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                getServiceMethod = sm.getMethod("getService", String.class);
            }
            IBinder b = (IBinder) getServiceMethod.invoke(null, SERVICE);
            if (b == null) {
                binder = null;
                descriptor = "";
                lastConnectError = "getService 返回 null";
                return false;
            }
            String desc;
            try { desc = b.getInterfaceDescriptor(); }
            catch (Throwable t) { desc = null; }
            if (desc != null && desc.length() > 0 && !DESCRIPTOR.equals(desc)) {
                binder = null;
                descriptor = desc;
                lastConnectError = "descriptor 不匹配: " + desc;
                return false;
            }
            binder = b;
            descriptor = desc == null ? "" : desc;
            return true;
        } catch (Throwable t) {
            binder = null;
            descriptor = "";
            lastConnectError = rootMessage(t);
            return false;
        }
    }

    public boolean isConnected() {
        IBinder b = binder;
        if (b == null) return false;
        try { return b.isBinderAlive(); } catch (Throwable t) { return false; }
    }

    public String descriptor() { return descriptor; }
    public String lastConnectError() { return lastConnectError; }

    public void disconnect() { binder = null; }

    /** 事务码 3：getData(appKey, dataId) -> String。只读。 */
    public String getData(String appKey, String key) throws RemoteException {
        IBinder b = binder;
        if (b == null) throw new RemoteException("binder not connected");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(appKey);
            data.writeString(key);
            boolean ok = b.transact(TRANSACT_GET_DATA, data, reply, 0);
            if (!ok) throw new RemoteException("transact(3) returned false");
            reply.readException();
            return reply.readString();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return c.getClass().getSimpleName() + ": " + String.valueOf(c.getMessage());
    }
}
