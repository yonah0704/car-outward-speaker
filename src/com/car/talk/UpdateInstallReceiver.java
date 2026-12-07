package com.car.talk;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

/**
 * 下载完 APK 后自动拉起系统安装界面（2026-12-07）。
 *
 * 说明：普通 App 没有静默安装权限，最后一步仍由系统安装器确认；
 * 这里做到「下载完不用回 App、不用找文件」，并提示用户开一次未知来源安装权限。
 */
public class UpdateInstallReceiver extends BroadcastReceiver {
    private static final String TAG = "CarTalkUpdate";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction()))
            return;
        long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
        SharedPreferences sp = ctx.getSharedPreferences("cartalk_update", Context.MODE_PRIVATE);
        if (id < 0 || id != sp.getLong("download_id", -1)) return;

        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return;
        Uri uri = dm.getUriForDownloadedFile(id);
        if (uri == null) {
            Log.w(TAG, "下载完成但拿不到 APK Uri");
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !ctx.getPackageManager().canRequestPackageInstalls()) {
            Log.w(TAG, "未授予安装未知应用权限，打开设置页让用户授权");
            Toast.makeText(ctx, "请先允许车外喊话安装未知应用，再点下载通知安装", Toast.LENGTH_LONG).show();
            try {
                Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()));
                s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(s);
            } catch (Throwable t) {
                Log.w(TAG, "打不开安装权限设置页: " + t);
            }
            return;
        }

        try {
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(install);
            Log.w(TAG, "已自动拉起 APK 安装界面");
        } catch (Throwable t) {
            Log.w(TAG, "自动拉起安装失败: " + t);
            Toast.makeText(ctx, "下载完成，请到「下载」目录手动安装", Toast.LENGTH_LONG).show();
        }
    }
}
