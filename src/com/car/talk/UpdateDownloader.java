package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 更新包下载（2026-12-07 引入，2026-12-08 改成 App 内自下载）。
 *
 * 为什么不再用系统 DownloadManager——实车（坦克400 / Android 9）两处硬伤：
 *   ① 目标目录：DownloadProvider 的 Helpers.isFilenameValid() 要求文件必须落在
 *      某个可写 StorageVolume 之下。本 ROM 的卷是
 *        VolumeInfo{emulated} path=/storage/emulated  mountUserId=-1
 *      ——没有 /storage/emulated/0 这一层，于是
 *      setDestinationInExternalPublicDir(DOWNLOADS, "x.apk") 被判
 *        W/DownloadManager: Path appears to be invalid: ...
 *      改默认 cache 分区能过这一关，但还有 ②：
 *   ② 调度约束：DownloadManager 的下载任务由 JobScheduler 执行，要求
 *      CONNECTIVITY 约束；本 ROM 的以太网 NetworkCapabilities 里缺
 *      NOT_ROAMING 位，导致 dumpsys jobscheduler 永远显示
 *        Unsatisfied constraints: CONNECTIVITY
 *      下载记录建了、total_bytes=-1、current_bytes=0，永远不开始也永远不失败
 *      ——界面上就是「一直显示下载中，永远弹不出安装」。
 *      而 App 自己的 HttpURLConnection 能正常访问 GitHub（UpdateChecker 已证明），
 *      说明网络本身是通的，只是系统下载服务被自家网络状态机卡住。
 *
 * 因此：App 内用 HttpURLConnection 下载到私有目录（getFilesDir()/update/），
 * 下载完通过 ApkProvider 给安装器一个 content:// URI。整条链路不碰
 * DownloadProvider 的路径校验，也不依赖 JobScheduler 的网络约束。
 */
public final class UpdateDownloader {
    private static final String TAG = "CarTalkUpdate";

    static final String SP = "cartalk_update";
    static final String K_VER = "download_ver";
    static final String K_STATE = "download_state";     // idle / downloading / completed / failed
    static final String K_BYTES = "download_bytes";
    static final String K_TOTAL = "download_total";
    static final String K_ERR = "download_error";
    static final String K_PATH = "download_path";
    static final String K_TS = "download_ts";           // 最后一次「有进展」的时间

    /** 卡住多久算失败：超过这个时间没有任何进展就别再让界面显示「下载中」 */
    private static final long STALL_MS = 90_000L;

    private static volatile Thread worker;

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
            final Context app = ctx.getApplicationContext();
            SharedPreferences sp = app.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String ver = version == null ? "" : version;

            if (ver.length() > 0 && ver.equals(sp.getString(K_VER, ""))) {
                String st = sp.getString(K_STATE, "idle");
                if ("downloading".equals(st) || "completed".equals(st)) {
                    o.put("ok", true);
                    o.put("already", true);
                    o.put("status", st);
                    return o;
                }
            }

            sp.edit().putString(K_VER, ver)
                     .putString(K_STATE, "downloading")
                     .putLong(K_BYTES, 0L)
                     .putLong(K_TOTAL, 0L)
                     .putString(K_ERR, "")
                     .putString(K_PATH, "")
                     .putLong(K_TS, System.currentTimeMillis())
                     .apply();

            start(app, url, ver);

            o.put("ok", true);
            o.put("status", "downloading");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", "后台下载启动失败: " + t.getMessage());
            } catch (Exception ignore) { }
        }
        return o;
    }

    private static synchronized void start(final Context app, final String url, final String ver) {
        if (worker != null && worker.isAlive()) {
            Log.w(TAG, "已有下载线程在跑，忽略重复入队");
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() { doDownload(app, url, ver); }
        }, "apk-download");
        worker = t;
        t.start();
    }

    private static void doDownload(Context app, String url, String ver) {
        SharedPreferences sp = app.getSharedPreferences(SP, Context.MODE_PRIVATE);
        File part = null;
        try {
            String safeVer = (ver == null || ver.length() == 0) ? "update"
                    : ver.replaceAll("[^0-9A-Za-z._-]", "_");
            File out = new File(ApkProvider.dir(app), "cartalk-" + safeVer + ".apk");
            part = new File(out.getAbsolutePath() + ".part");
            if (part.exists()) part.delete();

            String cur = url;
            HttpURLConnection c = null;
            for (int hop = 0; hop < 6; hop++) {
                c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000);
                c.setReadTimeout(25000);
                /* GitHub API 资产接口必须带这个头才会 302 到 APK 本体 */
                c.setRequestProperty("Accept", "application/octet-stream");
                c.setRequestProperty("User-Agent", "car-talk-updater/" + AppVersion.NAME);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    c = null;
                    if (loc == null) throw new IOException("重定向缺少 Location");
                    cur = loc.startsWith("http") ? loc : new URL(new URL(cur), loc).toString();
                    Log.w(TAG, "下载重定向 → " + cur);
                    continue;
                }
                if (code != 200) throw new IOException("HTTP " + code);

                long total = c.getContentLength();
                sp.edit().putLong(K_TOTAL, total)
                         .putLong(K_TS, System.currentTimeMillis()).apply();

                InputStream in = c.getInputStream();
                FileOutputStream fo = new FileOutputStream(part);
                try {
                    byte[] buf = new byte[64 * 1024];
                    long got = 0, lastPush = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fo.write(buf, 0, n);
                        got += n;
                        if (got - lastPush >= 128 * 1024) {
                            lastPush = got;
                            sp.edit().putLong(K_BYTES, got)
                                     .putLong(K_TS, System.currentTimeMillis()).apply();
                        }
                    }
                    fo.getFD().sync();
                    sp.edit().putLong(K_BYTES, got)
                             .putLong(K_TS, System.currentTimeMillis()).apply();
                    if (total > 0 && got != total)
                        throw new IOException("下载不完整 " + got + "/" + total);

                    if (out.exists() && !out.delete()) throw new IOException("旧文件删不掉");
                    if (!part.renameTo(out)) throw new IOException("重命名失败");
                    part = null;

                    sp.edit().putString(K_PATH, out.getAbsolutePath())
                             .putString(K_STATE, "completed")
                             .putLong(K_TS, System.currentTimeMillis()).apply();
                    Log.w(TAG, "下载完成 " + got + "B → " + out.getAbsolutePath());
                } finally {
                    try { fo.close(); } catch (Throwable ignore) { }
                    try { in.close(); } catch (Throwable ignore) { }
                    if (c != null) c.disconnect();
                    c = null;
                }

                /* 下载完立刻拉起安装器（必须在主线程 startActivity） */
                final Context appCtx = app;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() { UpdateInstallReceiver.launch(appCtx); }
                });
                return;
            }
            throw new IOException("重定向次数过多");
        } catch (Throwable t) {
            Log.w(TAG, "下载失败: " + t);
            if (part != null && part.exists()) part.delete();
            sp.edit().putString(K_STATE, "failed")
                     .putString(K_ERR, String.valueOf(t.getMessage()))
                     .putLong(K_TS, System.currentTimeMillis()).apply();
        } finally {
            synchronized (UpdateDownloader.class) {
                if (worker == Thread.currentThread()) worker = null;
            }
        }
    }

    /** status=idle/downloading/completed/failed，progress 0~100 */
    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String st = sp.getString(K_STATE, "idle");
            long got = sp.getLong(K_BYTES, 0L);
            long total = sp.getLong(K_TOTAL, 0L);
            o.put("ok", true);
            o.put("status", st);
            o.put("version", sp.getString(K_VER, ""));
            o.put("bytes", got);
            o.put("total", total);
            o.put("progress", total > 0 ? (int) (got * 100 / total) : 0);
            String err = sp.getString(K_ERR, "");
            if (err.length() > 0) o.put("error", err);

            if ("downloading".equals(st)) {
                long idle = System.currentTimeMillis() - sp.getLong(K_TS, 0L);
                Thread w = worker;
                boolean running = w != null && w.isAlive();
                if (!running) {
                    /* 线程已经不在了却还停在 downloading（进程重启 / 被杀）→ 判失败，
                       不让界面永远停在「下载中」 */
                    o.put("status", "failed");
                    o.put("error", "下载中断，请重试");
                } else if (idle > STALL_MS) {
                    o.put("status", "failed");
                    o.put("error", "下载 " + (STALL_MS / 1000) + " 秒无进展，请检查网络后重试");
                }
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
