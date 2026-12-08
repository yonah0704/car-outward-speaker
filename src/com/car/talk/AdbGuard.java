package com.car.talk;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;

/**
 * 让「USB 调试」在车机重启后自动恢复（2026-12-08）。
 *
 * 背景：方向盘语音键的「松开」只能从本机 adbd 的 logcat 里读到
 * （InputService 的 action=3 不走广播），而部分车机 ROM 每次重启都会把
 * USB 调试关掉 → adbd 不监听 → 松手事件永远拿不到。用户不可能每次都进
 * 开发者选项手动开。
 *
 * 前提：普通 App 写 Settings.Global 需要 WRITE_SECURE_SETTINGS，这个权限
 * 只能靠电脑一次性授予（重启不丢）：
 *     adb shell pm grant com.car.talk android.permission.WRITE_SECURE_SETTINGS
 * 授权后本类在开机/开界面时把 adb_enabled 写回 1，adbd 随即起来。
 *
 * 没有这个权限时本类只记一行日志，不做任何事——绝不假装成功。
 *
 * 仍需用户做的：adbd 起来后首次连接会弹「允许 USB 调试」，点一次即可
 * （本 ROM 的授权只对当前 TCP 连接生效，重启后要再点一次）。
 * 没点也没关系：松手会退化为「说完停顿 1.6 秒自动结束」。
 */
final class AdbGuard {
    private static final String TAG = "AdbGuard";
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";

    private AdbGuard() { }

    static boolean granted(Context c) {
        try {
            return c.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 开机 / 打开界面时调用：adb 被 ROM 关掉了就替用户开回来。 */
    static void ensureAdbOn(final Context ctx) {
        final Context c = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (!granted(c)) {
                        Log.w(TAG, "未授予 WRITE_SECURE_SETTINGS，跳过自动开 adb"
                                + "（电脑执行一次：adb shell pm grant com.car.talk " + PERM + "）");
                        return;
                    }
                    int cur = Settings.Global.getInt(c.getContentResolver(),
                            Settings.Global.ADB_ENABLED, 0);
                    if (cur == 1) {
                        Log.w(TAG, "USB 调试本来就是开的，不用动");
                        return;
                    }
                    Settings.Global.putInt(c.getContentResolver(),
                            Settings.Global.ADB_ENABLED, 1);
                    int now = Settings.Global.getInt(c.getContentResolver(),
                            Settings.Global.ADB_ENABLED, 0);
                    Log.w(TAG, "ROM 关掉了 USB 调试 → 已自动打开（现在=" + now + "）");
                } catch (Throwable t) {
                    Log.w(TAG, "自动开 USB 调试失败: " + t);
                }
            }
        }, "adb-guard").start();
    }
}
