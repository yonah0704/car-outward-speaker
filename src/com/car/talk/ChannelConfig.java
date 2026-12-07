package com.car.talk;

/**
 * 车外通道（QNX root telnet）参数的内存态。
 *
 * 只放纯值、不碰 Android/JSON，这样离线自检（test.sh 用标准 JVM 编译
 * QnxClient）不需要额外的 Context/SharedPreferences 桩。
 * 读写 SharedPreferences 的活由 ChannelStore 负责。
 */
public final class ChannelConfig {
    public static final String DEFAULT_HOST = "193.18.1.200";  // 坦克400 实车值
    public static final int DEFAULT_PORT = 23;
    public static final String DEFAULT_USER = "root";

    private static volatile String host = DEFAULT_HOST;
    private static volatile int port = DEFAULT_PORT;
    private static volatile String user = DEFAULT_USER;
    private static volatile String pass = "";
    private static volatile String hint = "";

    private ChannelConfig() { }

    public static String host() { return host; }
    public static int port() { return port; }
    public static String user() { return user; }
    public static String pass() { return pass; }
    public static String hint() { return hint; }
    public static String address() { return host + ":" + port; }

    static void set(String h, int p, String u, String pw) {
        host = (h == null || h.trim().isEmpty()) ? DEFAULT_HOST : h.trim();
        port = (p <= 0 || p > 65535) ? DEFAULT_PORT : p;
        user = (u == null || u.trim().isEmpty()) ? DEFAULT_USER : u.trim();
        pass = pw == null ? "" : pw;
    }

    /** 最近一次失败/成功的远端真实提示（如「root 需要密码」） */
    public static void setHint(String text) { hint = text == null ? "" : text; }

    static void resetDefaults() {
        host = DEFAULT_HOST;
        port = DEFAULT_PORT;
        user = DEFAULT_USER;
        pass = "";
        hint = "";
    }

    public static boolean isDefault() {
        return DEFAULT_HOST.equals(host) && port == DEFAULT_PORT && DEFAULT_USER.equals(user);
    }
}
