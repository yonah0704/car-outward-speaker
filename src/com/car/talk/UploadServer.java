package com.car.talk;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.List;

/**
 * 手机扫码上传用的内嵌 HTTP 服务。
 *
 * 为什么必须内嵌：车机没有文件管理器，插 U 盘也不一定认得出来（很多车机的
 * USB 只挂给媒体应用）。而「手机 → 车机」最通用、最不依赖第三方的东西就是
 * 局域网 HTTP：车机开一个端口，手机浏览器打开网页，选文件、上传、删。
 * 全程不需要账号、不需要云、不需要装 App，也不需要车机存储权限
 * （文件写进 App 私有目录）。
 *
 * 协议刻意做得很小：
 *   GET  /                 上传页面（assets/ui/upload.html）
 *   GET  /api/list         已有音效（JSON）
 *   POST /up?name=xxx      body 就是 WAV 原始字节
 *   POST /del?id=xxx       删一条
 *   GET  /ping             存活探测
 *
 * 不用 multipart/form-data：解析边界字符串容易出错，而文件名用查询参数带过来
 * 一样够用，页面是我们自己写的，不受浏览器表单限制。
 */
public class UploadServer {

    private static final String TAG = "UploadServer";
    public static final int PORT = 8088;

    private final Context ctx;
    private final SoundLib lib;

    private volatile boolean running = false;
    private ServerSocket server;
    private Thread thread;

    public UploadServer(Context c, SoundLib lib) {
        this.ctx = c;
        this.lib = lib;
    }

    public boolean isRunning() { return running; }

    public synchronized void start() {
        if (running) return;
        try {
            server = new ServerSocket(PORT);
            server.setReuseAddress(true);
            running = true;
            thread = new Thread(new Runnable() {
                @Override public void run() { loop(); }
            }, "cartalk-upload");
            thread.setDaemon(true);
            thread.start();
            Log.w(TAG, "上传服务已启动 :" + PORT + " 地址=" + bestIp());
        } catch (Exception e) {
            running = false;
            Log.w(TAG, "上传服务启动失败: " + e);
        }
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignore) { }
        server = null;
        thread = null;
        Log.w(TAG, "上传服务已停止");
    }

    private void loop() {
        while (running) {
            Socket s = null;
            try {
                s = server.accept();
                s.setSoTimeout(15000);
                handle(s);
            } catch (Exception e) {
                if (running) Log.w(TAG, "连接异常: " + e);
            } finally {
                try { if (s != null) s.close(); } catch (Exception ignore) { }
            }
        }
    }

    // ================================================================
    // 请求
    // ================================================================

    private void handle(Socket s) throws Exception {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        String reqLine = readLine(in);
        if (reqLine == null || reqLine.length() == 0) return;
        String[] parts = reqLine.split(" ");
        if (parts.length < 2) return;
        String method = parts[0];
        String path = parts[1];

        int contentLength = 0;
        String line;
        while ((line = readLine(in)) != null && line.length() > 0) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase();
                String v = line.substring(colon + 1).trim();
                if (k.equals("content-length")) {
                    try { contentLength = Integer.parseInt(v); } catch (Exception ignore) { }
                }
            }
        }
        if (contentLength < 0 || contentLength > 40 * 1024 * 1024) {
            send(out, 413, "text/plain; charset=utf-8", "文件太大".getBytes("UTF-8"));
            return;
        }

        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }

        if (path.equals("/") || path.equals("/index.html")) {
            send(out, 200, "text/html; charset=utf-8", asset("ui/upload.html"));
            return;
        }
        if (path.equals("/ping")) {
            send(out, 200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes("UTF-8"));
            return;
        }
        if (path.equals("/api/list")) {
            JSONArray a = new JSONArray();
            for (SoundLib.Sound snd : lib.all()) {
                JSONObject o = new JSONObject();
                o.put("id", snd.id);
                o.put("name", snd.name);
                o.put("duration", Math.round(snd.dur * 100) / 100.0);
                o.put("size", snd.pcm.length);
                a.put(o);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("items", a);
            o.put("slots", lib.slotsJson());
            o.put("profiles", lib.profilesJson());
            send(out, 200, "application/json; charset=utf-8", o.toString().getBytes("UTF-8"));
            return;
        }
        if (path.equals("/up") && "POST".equals(method)) {
            byte[] body = readBody(in, contentLength);
            String name = param(query, "name");
            String slotParam = param(query, "slot");
            try {
                SoundLib.Sound snd = lib.add(name, body);
                /* 上传一步到位：name/slot 指定时直接绑定到当前方案的对应格 */
                int bound = -1;
                if (slotParam != null && slotParam.length() > 0) {
                    try {
                        int idx = Integer.parseInt(slotParam);
                        if (lib.bind(idx, snd.id)) bound = idx;
                    } catch (Exception ignore) { }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("id", snd.id);
                o.put("name", snd.name);
                o.put("duration", Math.round(snd.dur * 100) / 100.0);
                o.put("slot", bound);
                send(out, 200, "application/json; charset=utf-8", o.toString().getBytes("UTF-8"));
            } catch (Exception e) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", e.getMessage() == null ? "导入失败" : e.getMessage());
                send(out, 200, "application/json; charset=utf-8", o.toString().getBytes("UTF-8"));
            }
            return;
        }
        if (path.equals("/del") && "POST".equals(method)) {
            if (contentLength > 0) readBody(in, contentLength);
            boolean ok = lib.delete(param(query, "id"));
            send(out, 200, "application/json; charset=utf-8",
                    ("{\"ok\":" + ok + "}").getBytes("UTF-8"));
            return;
        }
        send(out, 404, "text/plain; charset=utf-8", "not found".getBytes("UTF-8"));
    }

    private static String param(String query, String key) {
        if (query == null || query.length() == 0) return "";
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq < 0) continue;
            if (!kv.substring(0, eq).equals(key)) continue;
            try { return URLDecoder.decode(kv.substring(eq + 1), "UTF-8"); }
            catch (Exception e) { return kv.substring(eq + 1); }
        }
        return "";
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    private static byte[] readBody(InputStream in, int len) throws Exception {
        byte[] out = new byte[len];
        int off = 0;
        while (off < len) {
            int r = in.read(out, off, len - off);
            if (r < 0) break;
            off += r;
        }
        if (off == len) return out;
        byte[] cut = new byte[off];
        System.arraycopy(out, 0, cut, 0, off);
        return cut;
    }

    private static void send(OutputStream out, int code, String mime, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : code == 404 ? "Not Found" : "ERR") + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private byte[] asset(String path) throws Exception {
        InputStream in = ctx.getAssets().open(path);
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) b.write(buf, 0, r);
            return b.toByteArray();
        } finally { in.close(); }
    }

    // ================================================================
    // 地址与二维码
    // ================================================================

    /**
     * 车机的局域网地址。
     *
     * 优先 wlan0（连了 WiFi 或开了热点时就是它），其次其它非回环 IPv4。
     * 车机可能同时有 4G 的 rmnet 和 WiFi 的 wlan0，取错的话手机根本连不上 ——
     * 这也是为什么界面上要把地址原文写出来，扫码失败时还能手输。
     */
    public static String bestIp() {
        String fallback = null;
        try {
            List<NetworkInterface> nis = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : nis) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String nm = ni.getName();
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                        if (nm != null && nm.startsWith("wlan")) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "取地址失败: " + e);
        }
        return fallback == null ? "" : fallback;
    }

    /** 上传页地址 */
    public static String url() {
        String ip = bestIp();
        return ip.length() == 0 ? "" : "http://" + ip + ":" + PORT;
    }

    /**
     * 把地址渲染成 PNG 二维码（黑点画在白底上，留 4 个模块的静区）。
     * 返回 null 表示没有可用地址（车机没联网）。
     */
    public static byte[] qrPng(String text, int scale) {
        if (text == null || text.length() == 0) return null;
        try {
            boolean[][] m = QrCode.encode(text);
            int n = m.length;
            int quiet = 4;
            int w = (n + quiet * 2) * scale;
            int[] px = new int[w * w];
            java.util.Arrays.fill(px, 0xFFFFFFFF);
            for (int r = 0; r < n; r++) {
                for (int c = 0; c < n; c++) {
                    if (!m[r][c]) continue;
                    int y0 = (r + quiet) * scale, x0 = (c + quiet) * scale;
                    for (int dy = 0; dy < scale; dy++) {
                        int base = (y0 + dy) * w + x0;
                        for (int dx = 0; dx < scale; dx++) px[base + dx] = 0xFF000000;
                    }
                }
            }
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(
                    w, w, android.graphics.Bitmap.Config.ARGB_8888);
            b.setPixels(px, 0, w, 0, 0, w, w);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bo);
            b.recycle();
            return bo.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "生成二维码失败: " + t);
            return null;
        }
    }

    // ================================================================
    // U 盘导入（扫码之外的备用路径）
    // ================================================================

    /**
     * 扫描外接存储里的 WAV。
     *
     * Android 9 上 U 盘一般挂在 /storage/XXXX-XXXX 或 /mnt/media_rw/XXXX-XXXX。
     * 这里只做「读目录 + 找 .wav」，不做任何写操作，也不需要额外权限
     * （App 私有目录之外的读取在 API 28 上要 READ_EXTERNAL_STORAGE，manifest 里已有）。
     */
    public static JSONArray scanUsb(int maxDepth) {
        JSONArray out = new JSONArray();
        String[] roots = {"/storage", "/mnt/media_rw", "/mnt/usb", "/udisk"};
        for (String root : roots) {
            File d = new File(root);
            if (!d.isDirectory()) continue;
            File[] kids = d.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                String n = k.getName();
                /* 内置存储不是 U 盘；emulated 是 App 自己的外部目录 */
                if (n.equals("emulated") || n.equals("self") || n.equals("sdcard0")) continue;
                walk(k, 0, maxDepth, out);
            }
        }
        return out;
    }

    private static void walk(File dir, int depth, int maxDepth, JSONArray out) {
        if (depth > maxDepth || out.length() > 200) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                walk(f, depth + 1, maxDepth, out);
            } else {
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".wav")) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", f.getAbsolutePath());
                    o.put("name", f.getName());
                    o.put("size", f.length());
                    out.put(o);
                } catch (Exception ignore) { }
            }
        }
    }

    public static byte[] readFile(File f) throws Exception {
        if (f.length() > 40L * 1024 * 1024) throw new Exception("文件太大");
        byte[] out = new byte[(int) f.length()];
        InputStream in = new FileInputStream(f);
        try {
            int off = 0;
            while (off < out.length) {
                int r = in.read(out, off, out.length - off);
                if (r < 0) break;
                off += r;
            }
        } finally { in.close(); }
        return out;
    }
}
