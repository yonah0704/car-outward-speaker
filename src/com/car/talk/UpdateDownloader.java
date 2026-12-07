package com.car.talk;

import android.app.DownloadManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;

import org.json.JSONObject;

/**
 * 用户确认后用系统 DownloadManager 后台下载 APK（2026-12-07）。
 *
 * 原则：只下载，不打开下载页，不自动安装。下载完成由系统通知栏提示，
 * 用户自己点通知安装——车机更新必须用户全程可控。
 */
public final class UpdateDownloader {
    private static final String SP = "cartalk_update";
    private static final String K_ID = "download_id";
    private static final String K_VER = "download_ver";

    private UpdateDownloader() { }

    /** 返回 ok/id/version；已有同一版本的下载在跑就不重复入队 */
    public static JSONObject enqueue(Context ctx, String url, String version) {
        JSONObject o = new JSONObject();
        try {
            if (url == null || !url.startsWith("https://")) {
                o.put("ok", false);
                o.put("error", "下载地址无效");
                return o;
            }
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                o.put("ok", false);
                o.put("error", "车机不支持系统下载服务");
                return o;
            }
            SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            long old = sp.getLong(K_ID, -1);
            String oldVer = sp.getString(K_VER, "");
            if (old >= 0 && version != null && version.equals(oldVer)) {
                JSONObject s = status(ctx);
                String st = s.optString("status", "");
                if ("downloading".equals(st) || "completed".equals(st)) {
                    o.put("ok", true);
                    o.put("id", old);
                    o.put("already", true);
                    o.put("status", st);
                    return o;
                }
            }

            String name = "car-talk-v" + (version == null || version.length() == 0
                    ? "update" : version) + ".apk";
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            r.setTitle("车外喊话 " + version);
            r.setDescription("新版本已下载完成后，点此通知安装");
            r.setMimeType("application/vnd.android.package-archive");
            /* GitHub API 资产接口必须带这个头才会 302 到 APK 本体；
               国内车机 github.com 直链超时，API 资产链路实测可达。 */
            r.addRequestHeader("Accept", "application/octet-stream");
            r.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setAllowedOverMetered(true);
            r.setAllowedOverRoaming(false);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);

            long id = dm.enqueue(r);
            sp.edit().putLong(K_ID, id).putString(K_VER, version == null ? "" : version).apply();
            o.put("ok", true);
            o.put("id", id);
            o.put("status", "downloading");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", "后台下载启动失败: " + t.getMessage());
            } catch (Exception ignore) { }
        }
        return o;
    }

    /** status=idle/downloading/completed/failed，progress 0~100 */
    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("status", "idle");
            o.put("progress", 0);
            SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            long id = sp.getLong(K_ID, -1);
            if (id < 0) return o;
            o.put("id", id);
            o.put("version", sp.getString(K_VER, ""));

            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return o;
            DownloadManager.Query q = new DownloadManager.Query().setFilterById(id);
            Cursor c = dm.query(q);
            if (c == null || !c.moveToFirst()) {
                if (c != null) c.close();
                o.put("status", "idle");
                return o;
            }
            int colStatus = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
            int colNow = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
            int colTotal = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
            int colReason = c.getColumnIndex(DownloadManager.COLUMN_REASON);
            int st = colStatus >= 0 ? c.getInt(colStatus) : 0;
            long now = colNow >= 0 ? c.getLong(colNow) : 0;
            long total = colTotal >= 0 ? c.getLong(colTotal) : 0;
            int reason = colReason >= 0 ? c.getInt(colReason) : 0;
            c.close();

            o.put("bytes", now);
            o.put("total", total);
            o.put("progress", total > 0 ? (int) (now * 100 / total) : 0);
            if (st == DownloadManager.STATUS_SUCCESSFUL) {
                o.put("status", "completed");
                o.put("progress", 100);
            } else if (st == DownloadManager.STATUS_FAILED) {
                o.put("status", "failed");
                o.put("error", "下载失败（DownloadManager reason=" + reason + "）");
            } else if (st == DownloadManager.STATUS_PAUSED) {
                o.put("status", "downloading");
                o.put("error", "下载已暂停，恢复网络后继续");
            } else {
                o.put("status", "downloading");
            }
        } catch (Throwable t) {
            try {
                o.put("status", "failed");
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignore) { }
        }
        return o;
    }
}
