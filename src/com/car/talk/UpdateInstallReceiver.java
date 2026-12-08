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

import java.io.File;

/**
 * 下载完 APK 后自动拉起系统安装界面。
 *
 * 2026-12-08 的两条修法：
 *   ① 下载改由 App 自己完成（见 UpdateDownloader），文件在 getFilesDir()/update/，
 *      通过 ApkProvider（content://）交给安装器——安装器读不了 App 私有目录；
 *   ② DOWNLOAD_COMPLETE 广播保留（exported 已改 true），兼容从旧版本升级上来时
 *      DownloadManager 还留着的那条记录。
 *
 * 普通 App 没有静默安装权限，最后一步仍由系统安装器确认；
 * 这里做到「下载完不用回 App、不用找文件」。
 */
public class UpdateInstallReceiver extends BroadcastReceiver {
    private static final String TAG = "CarTalkUpdate";
    static final String K_ID = "download_id";
    static final String K_VER = "download_ver";
    static final String K_PATH = "download_path";
    static final String K_DONE = "installed_ver";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction()))
            return;
        long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
        SharedPreferences sp = ctx.getSharedPreferences(UpdateDownloader.SP, Context.MODE_PRIVATE);
        if (id < 0 || id != sp.getLong(K_ID, -1)) return;

        String ver = sp.getString(K_VER, "");
        if (!ver.isEmpty() && ver.equals(sp.getString(K_DONE, ""))) {
            Log.w(TAG, "该版本已处理过，忽略重复通知: " + ver);
            return;
        }
        launch(ctx);
    }

    /**
     * 拉起系统安装器。幂等：同一版本只拉一次。
     *
     * @return true=已拉起安装界面；false=没装（文件缺失 / 缺未知来源权限）
     */
    public static boolean launch(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(UpdateDownloader.SP, Context.MODE_PRIVATE);
        String ver = sp.getString(K_VER, "");
        if (!ver.isEmpty() && ver.equals(sp.getString(K_DONE, ""))) {
            Log.w(TAG, "该版本已自动装过，跳过: " + ver);
            return true;
        }

        Uri uri = selfDownloadedUri(ctx, sp);
        if (uri == null) uri = legacyDownloadedUri(ctx, sp);
        if (uri == null) {
            Log.w(TAG, "没有可安装的 APK（文件缺失 / 旧下载记录拿不到 URI）");
            return false;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !ctx.getPackageManager().canRequestPackageInstalls()) {
            /* 2026-12-08 实车 bug：原来这里直接弹设置页就 return，用户勾选返回后
               没有任何东西重新触发安装（设置页是 NEW_TASK 从后台起的，返回多半
               直接回桌面，onResume 都不一定走）→「勾了授权就没下文」。
               改为拉透明桥接 Activity：它用 startActivityForResult 拉授权页，
               用户勾完返回 onActivityResult 里权限已给，立即续拉安装器。 */
            Log.w(TAG, "未授予安装未知应用权限 → 走授权桥（勾完自动续装）");
            Toast.makeText(ctx, "请在弹出的页面允许车外喊话安装应用，勾选后会自动继续安装", Toast.LENGTH_LONG).show();
            try {
                Intent bridge = new Intent(ctx, InstallPermissionBridge.class);
                bridge.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(bridge);
            } catch (Throwable t) {
                Log.w(TAG, "打不开授权桥: " + t);
            }
            return false;
        }

        try {
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            /* 显式给安装器授权：部分 ROM 对 provider 的隐式 grant 不稳 */
            try {
                ctx.grantUriPermission("com.android.packageinstaller", uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignore) { }
            ctx.startActivity(install);
            if (!ver.isEmpty()) sp.edit().putString(K_DONE, ver).apply();
            Log.w(TAG, "已拉起 APK 安装界面 " + ver + " ← " + uri);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "拉起安装失败: " + t);
            Toast.makeText(ctx, "下载完成，请到「下载」目录手动安装", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    /** 新版：App 自己下载到私有目录，经 ApkProvider 暴露 */
    private static Uri selfDownloadedUri(Context ctx, SharedPreferences sp) {
        String path = sp.getString(K_PATH, "");
        if (path.length() == 0) return null;
        File f = new File(path);
        if (!f.isFile() || f.length() <= 0) {
            Log.w(TAG, "下载文件不存在或为空: " + path);
            return null;
        }
        return Uri.parse("content://" + ApkProvider.AUTHORITY + "/" + Uri.encode(f.getName()));
    }

    /** 旧版：DownloadManager 那条记录（从 1.2.x 升级上来时可能还在） */
    private static Uri legacyDownloadedUri(Context ctx, SharedPreferences sp) {
        long id = sp.getLong(K_ID, -1);
        if (id < 0) return null;
        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return null;
        return dm.getUriForDownloadedFile(id);
    }
}
