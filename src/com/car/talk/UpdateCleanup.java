package com.car.talk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;

/**
 * 安装完成后清理残余安装包（2026-12-08 引入）。
 *
 * 在线更新下载到 getFilesDir()/update/，装完必须删：
 * 每次更新留一个 ~190KB 的 APK，反复更新就是纯垃圾；车上空间不大，
 * 而且用户明确要求「装完别留残余」。
 *
 * 两条触发路径（缺一不可）：
 *   ① MY_PACKAGE_REPLACED —— 安装成功系统广播，最及时；
 *   ② 冷启动兜底 —— 本 ROM 有拦跨应用广播的前科（DOWNLOAD_COMPLETE 就被拦过），
 *      所以每次开 App 再核一次：当前版本 >= 下载版本 = 已经装上 → 补清。
 *
 * 安全边界（非常重要）：
 *   - 只删 update/ 下的 .apk / .part，绝不碰 files/lib/ 九格音效库、SharedPreferences
 *     或其它任何目录；
 *   - 「下载了但还没装」时绝不能删 —— 用户还等着装，删了就得重新下。
 *     冷启动路径用版本比较守住：当前版本 < 下载版本 → 保留。
 */
public class UpdateCleanup extends BroadcastReceiver {
    private static final String TAG = "CarTalkUpdate";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        Log.w(TAG, "安装完成广播 → 清理残余安装包");
        cleanup(ctx.getApplicationContext(), true);
    }

    /**
     * 清理 update/ 下所有 APK 与半成品 .part。
     *
     * @param force true=已确认安装成功（来自安装完成广播），无条件清；
     *              false=冷启动兜底，仅当「当前版本 >= 下载版本」时才清
     * @return 实际删除的文件数
     */
    public static int cleanup(Context ctx, boolean force) {
        int removed = 0;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(
                    UpdateDownloader.SP, Context.MODE_PRIVATE);
            String downloaded = sp.getString(UpdateInstallReceiver.K_VER, "");
            if (!force) {
                if (downloaded.length() == 0) return 0;
                int cmp = compareVersion(AppVersion.NAME, downloaded);
                if (cmp < 0) {
                    Log.w(TAG, "当前 " + AppVersion.NAME + " < 下载 " + downloaded
                            + "：尚未安装，保留安装包");
                    return 0;
                }
            }

            File dir = ApkProvider.dir(ctx);
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName().toLowerCase();
                    if (!n.endsWith(".apk") && !n.endsWith(".part")) continue;
                    if (f.delete()) {
                        removed++;
                        Log.w(TAG, "清理残余安装包 " + f.getName());
                    }
                }
            }
            if (removed > 0) {
                /* 只重置下载状态，绝不动 installed_ver（K_DONE）——
                   否则冷启动会把「已拉起过安装」误判成没有，又弹一次安装器。 */
                sp.edit().putString(UpdateDownloader.K_STATE, "idle")
                         .putString(UpdateDownloader.K_PATH, "")
                         .putLong(UpdateDownloader.K_BYTES, 0L)
                         .putLong(UpdateDownloader.K_TOTAL, 0L)
                         .putString(UpdateDownloader.K_ERR, "")
                         .apply();
                Log.w(TAG, "已清理 " + removed + " 个残余安装包 ← " + dir);
            }
        } catch (Throwable t) {
            Log.w(TAG, "清理残余安装包失败: " + t);
        }
        return removed;
    }

    /** 版本号比较："1.2.21" vs "1.2.20" → 正数=前者更新；非数字段按字典序 */
    static int compareVersion(String a, String b) {
        String[] aa = a.split("\\.");
        String[] bb = b.split("\\.");
        int n = Math.max(aa.length, bb.length);
        for (int i = 0; i < n; i++) {
            String x = i < aa.length ? aa[i] : "0";
            String y = i < bb.length ? bb[i] : "0";
            int c;
            try {
                c = Integer.compare(Integer.parseInt(x), Integer.parseInt(y));
            } catch (Throwable t) {
                c = x.compareTo(y);
            }
            if (c != 0) return c;
        }
        return 0;
    }
}
