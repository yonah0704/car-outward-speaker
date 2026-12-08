package com.car.talk;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;

/**
 * 「安装未知应用」授权续接桥（2026-12-08 实车 bug 修复）。
 *
 * 问题实车复现：从 1.2.19 在线更新到 1.2.20，下载完成，弹了「安装未知应用」
 * 授权设置页，用户勾选返回后**没有下文，安装器不弹**。
 * 根因：UpdateInstallReceiver.launch() 检测到没权限时弹设置页就 return false，
 * 之后没有任何东西重新调用 launch；设置页是用 NEW_TASK 从后台启动的，
 * 用户勾完返回多半直接回桌面，App 的 onResume 都不一定走。
 *
 * 修法：这个透明 Activity 用 startActivityForResult 拉起授权页（而不是普通
 * startActivity），用户勾完返回时 onActivityResult 一定会回到这里，此时权限
 * 已授予，直接调 UpdateInstallReceiver.launch() 续拉系统安装器。
 * 不依赖用户是否返回 App、不依赖通知是否还在。
 *
 * 只在 update 链路需要授权时由 launch() 拉起，用完即 finish，无 UI。
 */
public class InstallPermissionBridge extends Activity {
    private static final String TAG = "CarTalkUpdate";
    private static final int REQ_INSTALL_PERM = 9101;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Log.w(TAG, "授权桥启动，SDK=" + Build.VERSION.SDK_INT
                + " canInstall=" + canInstall());
        if (canInstall()) {
            // 已经有权限（比如重复进来）：直接续装
            launchAndFinish();
            return;
        }
        try {
            Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(s, REQ_INSTALL_PERM);
            Log.w(TAG, "授权桥：已拉起安装未知应用设置页");
        } catch (Throwable t) {
            Log.w(TAG, "授权桥：打不开设置页 " + t);
            finish();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_INSTALL_PERM) return;
        Log.w(TAG, "授权桥：设置页返回 canInstall=" + canInstall());
        if (canInstall()) {
            launchAndFinish();
        } else {
            /* 用户没勾（取消）：不强推，finish 掉透明页，界面恢复原状。
               下次点「检查更新/下载」或 App 回到前台时仍会再走 launch。 */
            Log.w(TAG, "授权桥：用户未授权，放弃本次安装");
            finish();
        }
    }

    private boolean canInstall() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        return getPackageManager().canRequestPackageInstalls();
    }

    private void launchAndFinish() {
        try {
            Log.w(TAG, "授权桥：权限已给 → 续拉安装器");
            UpdateInstallReceiver.launch(getApplicationContext());
        } catch (Throwable t) {
            Log.w(TAG, "授权桥：续拉安装器异常 " + t);
        }
        finish();
    }
}
