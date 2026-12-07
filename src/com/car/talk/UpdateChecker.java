package com.car.talk;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 手动检查 GitHub 上的新版本（2026-12-07）。
 *
 * 先查 GitHub Releases/latest（正式发布渠道）；仓库还没发 Release 时退回到
 * main 分支的 version.json，保证开源后每次更新都有可检查的入口。
 * 只查询、不静默下载、不自动安装——车机更新必须用户手动确认。
 */
public final class UpdateChecker {
    private static final String TAG = "CarTalkUpdate";

    private UpdateChecker() { }

    public static JSONObject check(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("current", AppVersion.NAME);
            String raw = null;
            String source = "release";
            try {
                raw = fetch(AppVersion.RELEASE_API);
            } catch (Exception e) {
                Log.w(TAG, "Releases API 不可用，退回 version.json: " + e);
                raw = fetch(AppVersion.VERSION_JSON);
                source = "version.json";
            }

            JSONObject latest;
            if (source.equals("release")) {
                JSONObject rel = new JSONObject(raw);
                latest = new JSONObject();
                latest.put("version", clean(rel.optString("tag_name", "")));
                JSONArray assets = rel.optJSONArray("assets");
                String url = rel.optString("html_url", AppVersion.RELEASE_PAGE);
                if (assets != null && assets.length() > 0) {
                    JSONObject a = assets.optJSONObject(0);
                    if (a != null && a.optString("browser_download_url", "").length() > 0)
                        url = a.optString("browser_download_url");
                }
                latest.put("url", url);
                latest.put("notes", rel.optString("body", ""));
            } else {
                latest = new JSONObject(raw);
                String url = latest.optString("apk_url", "");
                if (url.length() == 0) url = AppVersion.RELEASE_PAGE;
                latest.put("url", url);
            }

            String v = clean(latest.optString("version", ""));
            o.put("latest", v);
            o.put("update", newer(v, AppVersion.NAME));
            o.put("url", latest.optString("url", AppVersion.RELEASE_PAGE));
            o.put("notes", latest.optString("notes", ""));
            o.put("source", source);
        } catch (Exception e) {
            Log.w(TAG, "检查更新失败: " + e);
            try {
                o.put("latest", "");
                o.put("update", false);
                o.put("url", AppVersion.RELEASE_PAGE);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignore) { }
        }
        return o;
    }

    private static String clean(String v) {
        if (v == null) return "";
        return v.trim().replaceFirst("^[vV]", "");
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent", "car-outward-speaker-update-check");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /** 1.10.0 必须大于 1.9.0：按数字段比，不用字符串比较 */
    static boolean newer(String latest, String current) {
        int[] a = nums(latest), b = nums(current);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x > y) return true;
            if (x < y) return false;
        }
        return false;
    }

    private static int[] nums(String v) {
        if (v == null) return new int[0];
        String[] parts = clean(v).split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i].replaceAll("[^0-9]", "")); }
            catch (Exception e) { out[i] = 0; }
        }
        return out;
    }
}
