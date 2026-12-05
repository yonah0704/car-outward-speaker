package com.car.talk;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * ICCOA Carlink(com.beantechs.linkfusion) 的启用 / 禁用。
 *
 * 背景（2026-12-05 实车）：方向盘语音键长按原本由 ICCOA 接走去开 Carlink，
 * 还会断掉车机热点。本 App 要独占长按做喊话，就得让它禁用；关掉喊话开关时
 * 又必须把它还回去，否则原车长按变成「按了没任何反应」——用户实测反馈的
 * 正是「关闭选项后并未恢复原车那个长按的功能」，而旧版只会弹一条红色
 * toast 让用户自己去电脑上敲 adb。
 *
 * 权限现实：setApplicationEnabledSetting / pm 命令需要
 * android.permission.CHANGE_COMPONENT_ENABLED_STATE（signature|privileged），
 * 普通第三方 App 拿不到。实车实测：API 抛 SecurityException、pm 命令 exit=255。
 * 因此本类**不再被开关切换自动调用**（自动翻转成 enabled 会让下次开启又和
 * Carlink 抢长按），只保留 isEnabled() 只读检测 + setEnabled() 供
 * `--es test iccoa` 自检用。真正停用/启用由页面「去停用 / 去启用」按钮
 * 跳系统「应用信息」页、以 system 权限执行。
 */
public final class Iccoa {
    private static final String TAG = "CarTalkIccoa";
    public static final String PKG = "com.beantechs.linkfusion";
    public static final String CMD_DISABLE = "adb shell pm disable-user " + PKG;
    public static final String CMD_ENABLE  = "adb shell pm enable " + PKG;

    /** 一键修复任务的对外状态：idle | running | ok | fail（页面轮询展示） */
    public static volatile String fixStatus = "idle";
    public static volatile String fixMsg = "";
    private static volatile Thread fixThread;

    private Iccoa() { }

    /** 当前是否处于启用状态（启用 = 能接走原车长按） */
    public static boolean isEnabled(Context ctx) {
        try {
            int s = ctx.getPackageManager().getApplicationEnabledSetting(PKG);
            return s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                || s == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 尽力把 ICCOA 设成目标状态。两条路都试，每次都以 isEnabled 复核，
     * 绝不凭 exit code / 无异常就误报成功：
     *   ① PackageManager.setApplicationEnabledSetting（正规 API）
     *   ② Runtime.exec("pm enable / pm disable-user")（部分车机 ROM 会放行）
     */
    public static boolean setEnabled(Context ctx, boolean enable) {
        if (isEnabled(ctx) == enable) {
            Log.w(TAG, "已是目标状态 enabled=" + enable + "，无需改动");
            return true;
        }
        // ① 标准 API
        try {
            ctx.getPackageManager().setApplicationEnabledSetting(PKG,
                    enable ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                           : PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
            if (isEnabled(ctx) == enable) {
                Log.w(TAG, "API 成功：ICCOA enabled=" + enable);
                return true;
            }
            Log.w(TAG, "API 调用返回，但状态未变");
        } catch (Throwable t) {
            Log.w(TAG, "API 不可用（缺系统权限）: " + t);
        }
        // ② pm 命令
        try {
            Process p = Runtime.getRuntime().exec(enable
                    ? new String[]{"pm", "enable", PKG}
                    : new String[]{"pm", "disable-user", PKG});
            StringBuilder out = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) out.append(line).append(' ');
            r.close();
            int code = p.waitFor();
            Log.w(TAG, "pm 命令 exit=" + code + " out=" + out.toString().trim());
            if (isEnabled(ctx) == enable) {
                Log.w(TAG, "pm 命令成功：ICCOA enabled=" + enable);
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "pm 命令失败: " + t);
        }
        Log.w(TAG, "无法自动切换 ICCOA（普通 App 无系统权限），目标 enabled=" + enable
                + "，需电脑执行：" + (enable ? CMD_ENABLE : CMD_DISABLE));
        return false;
    }

    /**
     * 一键修复（后台线程）：把 ICCOA 切到目标状态。
     * ① 先试普通 App 的系统 API / 本进程 pm（有 ROM 放行就直接成）；
     * ② 失败则走 LocalAdb 连本车 adbd 执行 pm —— 首次会弹「允许USB调试」，
     *    用户勾「一律允许」后永久生效，之后全自动。
     * 状态与消息写入 fixStatus / fixMsg，页面轮询展示。
     */
    public static synchronized void startFix(final Context ctx, final boolean enable) {
        if (fixThread != null && fixThread.isAlive()) {
            Log.w(TAG, "一键修复已在进行中，忽略重复触发");
            return;
        }
        fixStatus = "running";
        fixMsg = enable ? "正在恢复手车互联…" : "正在停用手车互联…";
        fixThread = new Thread(new Runnable() { @Override public void run() {
            try {
                if (setEnabled(ctx, enable)) {
                    fixStatus = "ok";
                    fixMsg = enable ? "手车互联已恢复：原车长按可用"
                                    : "手车互联已停用：长按语音键只喊话";
                    return;
                }
                // ③ 本机 ADB：普通 App 拿不到的 CHANGE_COMPONENT_ENABLED_STATE，
                //    adbd(shell uid) 有。首次触发车机屏幕授权框。
                fixMsg = "通过本车 adb 执行（首次需在车机屏幕点「允许USB调试」并勾「一律允许" +
                        "」）…";
                String out = LocalAdb.run(ctx, enable
                        ? "pm enable " + PKG
                        : "pm disable-user " + PKG);
                Log.w(TAG, "本车 adb 执行完成 out=" + out + " 复核 enabled=" + isEnabled(ctx));
                if (isEnabled(ctx) == enable) {
                    fixStatus = "ok";
                    fixMsg = enable ? "手车互联已恢复：原车长按可用"
                                    : "手车互联已停用：长按语音键只喊话，热点不受影响";
                } else {
                    fixStatus = "fail";
                    fixMsg = "adb 执行了但状态未变：" + out;
                }
            } catch (Throwable t) {
                fixStatus = "fail";
                String m = t.getMessage();
                fixMsg = (m == null || m.isEmpty()) ? t.toString() : m;
                Log.w(TAG, "一键修复失败: " + t);
            }
        }}, "iccoa-fix");
        fixThread.start();
    }
}
