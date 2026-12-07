package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

/**
 * 车外通道参数的持久化层（SharedPreferences + 页面 JSON）。
 * 纯值本体在 ChannelConfig，这样 QnxClient 可以离线编译测试。
 */
public final class ChannelStore {
    private static final String TAG = "ChannelStore";
    private static final String SP = "cartalk";
    private static final String K_HOST = "qnx_host";
    private static final String K_PORT = "qnx_port";
    private static final String K_USER = "qnx_user";
    private static final String K_PASS = "qnx_pass";

    private ChannelStore() { }

    /** 进程/界面启动时调用一次：把已保存的通道参数装进 ChannelConfig */
    public static void init(Context c) {
        if (c == null) return;
        SharedPreferences sp = c.getApplicationContext()
                .getSharedPreferences(SP, Context.MODE_PRIVATE);
        ChannelConfig.set(
                sp.getString(K_HOST, ChannelConfig.DEFAULT_HOST),
                sp.getInt(K_PORT, ChannelConfig.DEFAULT_PORT),
                sp.getString(K_USER, ChannelConfig.DEFAULT_USER),
                sp.getString(K_PASS, ""));
    }

    public static void save(Context c, String h, int p, String u, String pw) {
        ChannelConfig.set(h, p, u, pw);
        if (c != null) {
            c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE)
                    .edit()
                    .putString(K_HOST, ChannelConfig.host())
                    .putInt(K_PORT, ChannelConfig.port())
                    .putString(K_USER, ChannelConfig.user())
                    .putString(K_PASS, ChannelConfig.pass() == null ? "" : ChannelConfig.pass())
                    .apply();
        }
        Log.i(TAG, "通道已保存: " + ChannelConfig.address() + " user=" + ChannelConfig.user());
    }

    public static void reset(Context c) {
        ChannelConfig.resetDefaults();
        if (c != null) {
            c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE)
                    .edit().remove(K_HOST).remove(K_PORT).remove(K_USER).remove(K_PASS).apply();
        }
        Log.i(TAG, "通道已恢复默认: " + ChannelConfig.address());
    }

    public static JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("host", ChannelConfig.host());
            o.put("port", ChannelConfig.port());
            o.put("user", ChannelConfig.user());
            o.put("has_pass", ChannelConfig.pass() != null && !ChannelConfig.pass().isEmpty());
            o.put("hint", ChannelConfig.hint());
            o.put("is_default", ChannelConfig.isDefault());
        } catch (Exception ignore) { }
        return o;
    }
}
