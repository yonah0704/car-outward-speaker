package android.util;

/** 离线自检用的最小 stub：让 QnxClient / LiveTalk 能在标准 JVM 上加载（不参与 APK 构建） */
public class Log {
    public static int v(String tag, String msg) { return 0; }
    public static int d(String tag, String msg) { return 0; }
    public static int i(String tag, String msg) { return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int e(String tag, String msg) { return 0; }
}
