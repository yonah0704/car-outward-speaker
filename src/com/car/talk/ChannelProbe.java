package com.car.talk;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 车外通道自动探测。
 *
 * 坦克400 上是 193.18.1.200:23（QNX telnetd root 无密码），但换车型后：
 *  - 内网网段可能不同（193.18.1.x / 172.16.x.x / 192.168.x.x）
 *  - 地址可能不同，甚至同一车型不同软件版本也不同
 *  - root 可能需要密码
 *
 * 所以这里不做「猜一个固定 IP」，而是：
 *  1. 读 /proc/net/route 拿到本机实际可达的内网网段
 *  2. 在每个网段里扫 23 端口（并发，短超时）
 *  3. 对能连上的地址做 telnet 登录探测，判断能否拿到 root shell
 *
 * 结果全部返回给界面，由用户选一个通道保存，后续 QnxClient 直接用它。
 */
public final class ChannelProbe {
    private static final String TAG = "ChannelProbe";
    private static final int PORT = 23;
    private static final int TCP_TIMEOUT_MS = 300;
    private static final int MAX_HOSTS_PER_SUBNET = 254;
    private static final int MAX_LOGIN_PROBES = 6;

    private ChannelProbe() { }

    public static JSONObject scan(Context ctx, JSONArray out) {
        JSONObject result = new JSONObject();
        long t0 = System.currentTimeMillis();
        List<String> nets = localSubnets();

        /* 两级扫描：先试每段的常见地址（多数车型 1 秒内出结果），
           全都没响应再全段扫，避免每次探测都等 20 秒。 */
        List<String> quick = quickCandidates(nets);
        List<String> open = tcpScan(quick);
        int scanned = quick.size();
        if (open.isEmpty()) {
            List<String> full = fullCandidates(nets);
            Log.i(TAG, "常见地址无响应，转入全段扫描 " + full.size() + " 个");
            open = tcpScan(full);
            scanned += full.size();
        }
        Log.i(TAG, "候选 " + scanned + " 个，23 端口可达: " + open);

        JSONArray rows = new JSONArray();
        int probes = 0;
        for (String h : open) {
            if (probes++ >= MAX_LOGIN_PROBES) break;
            JSONObject r = probeLogin(h, PORT);
            try {
                r.put("host", h);
                r.put("port", PORT);
            } catch (Exception ignore) { }
            rows.put(r);
        }
        try {
            result.put("ok", true);
            result.put("elapsed_ms", System.currentTimeMillis() - t0);
            result.put("scanned", scanned);
            result.put("reachable", open.size());
            result.put("results", rows);
            result.put("current", ChannelStore.toJson());
        } catch (Exception ignore) { }
        return result;
    }

    /** 第一级：本机配置地址 + 各内网网段的常见主机 */
    private static List<String> quickCandidates(List<String> nets) {
        Set<String> out = new LinkedHashSet<>();
        out.add(ChannelConfig.host());
        String[] common = {"1", "2", "100", "128", "200", "254"};
        for (String net : nets) {
            for (String last : common) out.add(net + "." + last);
        }
        if (out.size() <= 1) {
            String[] fallback = {"193.18.1", "172.16.0", "172.16.1", "192.168.1", "192.168.100"};
            for (String n : fallback) for (String last : common) out.add(n + "." + last);
        }
        return new ArrayList<>(out);
    }

    /** 第二级：每个网段全扫（换车型后不知道地址时兜底） */
    private static List<String> fullCandidates(List<String> nets) {
        Set<String> out = new LinkedHashSet<>();
        for (String net : nets) {
            for (int i = 1; i <= MAX_HOSTS_PER_SUBNET; i++) out.add(net + "." + i);
        }
        if (out.isEmpty()) {
            out.add(ChannelConfig.host());
        }
        return new ArrayList<>(out);
    }

    /** 解析 /proc/net/route，返回可达的内网 /24 前缀（如 193.18.1） */
    static List<String> localSubnets() {
        List<String> nets = new ArrayList<>();
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/net/route"), "UTF-8"));
            String line = r.readLine();     // 表头
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 8) continue;
                long dest = parseLeHex(f[1]);
                long mask = parseLeHex(f[7]);
                long gw = parseLeHex(f[2]);
                if (dest == 0 && mask == 0) {
                    // 默认路由：网关本身通常就是同网段设备，拿网关的出网地址兜底
                    if (gw != 0) addNet(nets, gw, 24);
                    continue;
                }
                if (dest == 0) continue;
                int prefix = Long.bitCount(mask);
                if (prefix < 16 || prefix > 30) continue;
                if ((dest & 0xFF) == 0 && prefix == 24) addNet(nets, dest, 24);
                else addNet(nets, dest, prefix);
            }
        } catch (Throwable e) {
            Log.w(TAG, "读 /proc/net/route 失败: " + e.getMessage());
        } finally {
            if (r != null) try { r.close(); } catch (IOException ignore) { }
        }
        // 只保留 /24 前缀（扫描粒度）
        List<String> only24 = new ArrayList<>();
        for (String n : nets) {
            int i = n.lastIndexOf('.');
            if (i > 0) only24.add(n.substring(0, i));
        }
        return only24;
    }

    private static void addNet(List<String> nets, long ip, int prefix) {
        if (prefix > 24) return;
        String s = ipStr(ip);
        if (s.startsWith("0.") || s.startsWith("127.")) return;
        String net = s.substring(0, s.lastIndexOf('.'));
        if (!nets.contains(net)) nets.add(net);
    }

    private static long parseLeHex(String hex) {
        try { return Long.parseLong(hex.trim(), 16) & 0xFFFFFFFFL; }
        catch (Exception e) { return 0; }
    }

    private static String ipStr(long v) {
        return ((v) & 0xFF) + "." + ((v >> 8) & 0xFF) + "." + ((v >> 16) & 0xFF) + "." + ((v >> 24) & 0xFF);
    }

    /** 并发探测 TCP 23 端口，返回可达地址（保持候选顺序） */
    private static List<String> tcpScan(List<String> hosts) {
        List<String> open = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(48);
        try {
            List<Future<Boolean>> fs = new ArrayList<>();
            for (String h : hosts) {
                fs.add(pool.submit(new Callable<Boolean>() {
                    @Override public Boolean call() { return tcpOpen(h, PORT, TCP_TIMEOUT_MS); }
                }));
            }
            for (int i = 0; i < fs.size(); i++) {
                try { if (fs.get(i).get()) open.add(hosts.get(i)); }
                catch (Exception ignore) { }
            }
        } finally {
            pool.shutdownNow();
        }
        return open;
    }

    private static boolean tcpOpen(String host, int port, int timeout) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeout);
            return true;
        } catch (Throwable e) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignore) { }
        }
    }

    /** 对单个地址做 telnet 登录探测 */
    public static JSONObject probeLogin(String host, int port) {
        JSONObject o = new JSONObject();
        Socket sock = null;
        long t0 = System.currentTimeMillis();
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), 900);
            sock.setSoTimeout(250);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            ByteArrayOutputStream plain = new ByteArrayOutputStream();

            String banner = readUntil(in, out, plain, new String[]{"login:", "#"}, 3000);
            boolean rootAlready = banner.contains("#");
            boolean hasLogin = banner.contains("login:");

            if (!hasLogin && !rootAlready) {
                o.put("state", "tcp_only");
                o.put("hint", tail(banner));
                o.put("ms", System.currentTimeMillis() - t0);
                return o;
            }
            if (!rootAlready) {
                writeLine(out, ChannelConfig.user());
                String afterUser = readUntil(in, out, plain,
                        new String[]{"#", "Password:", "password:"}, 3500);
                if (afterUser.contains("Password:") || afterUser.contains("password:")) {
                    writeLine(out, ChannelConfig.pass());
                    String afterPass = readUntil(in, out, plain, new String[]{"#"}, 3500);
                    if (!afterPass.contains("#")) {
                        o.put("state", "need_password");
                        o.put("hint", tail(afterPass));
                        o.put("ms", System.currentTimeMillis() - t0);
                        return o;
                    }
                } else if (!afterUser.contains("#")) {
                    o.put("state", "login_refused");
                    o.put("hint", tail(afterUser));
                    o.put("ms", System.currentTimeMillis() - t0);
                    return o;
                }
            }
            o.put("state", "root");
            o.put("hint", "root shell 可用");
            o.put("ms", System.currentTimeMillis() - t0);
            return o;
        } catch (Throwable e) {
            try {
                o.put("state", "error");
                o.put("hint", String.valueOf(e.getMessage()));
                o.put("ms", System.currentTimeMillis() - t0);
            } catch (Exception ignore) { }
            return o;
        } finally {
            if (sock != null) try { sock.close(); } catch (IOException ignore) { }
        }
    }

    private static final int IAC = 0xFF, DONT = 0xFE, DO = 0xFD, WONT = 0xFC, WILL = 0xFB, SB = 0xFA, SE = 0xF0;

    /** 读到出现任一 marker 或超时；顺带回 telnet 协商（全部拒绝） */
    private static String readUntil(InputStream in, OutputStream out, ByteArrayOutputStream plain,
                                    String[] markers, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[2048];
        while (System.currentTimeMillis() < deadline) {
            int n;
            try { n = in.read(buf); }
            catch (java.net.SocketTimeoutException e) { continue; }
            if (n < 0) break;
            int i = 0;
            while (i < n) {
                int b = buf[i] & 0xFF;
                if (b == IAC) {
                    if (i + 1 >= n) break;
                    int cmd = buf[i + 1] & 0xFF;
                    if (cmd == DO || cmd == DONT) {
                        if (i + 2 < n) { out.write(new byte[]{(byte) IAC, (byte) WONT, (byte) buf[i + 2]}); out.flush(); }
                        i += 3;
                    } else if (cmd == WILL || cmd == WONT) {
                        if (i + 2 < n) { out.write(new byte[]{(byte) IAC, (byte) DONT, (byte) buf[i + 2]}); out.flush(); }
                        i += 3;
                    } else if (cmd == SB) {
                        int j = i + 2;
                        while (j + 1 < n && !((buf[j] & 0xFF) == IAC && (buf[j + 1] & 0xFF) == SE)) j++;
                        i = j + 2;
                    } else if (cmd == IAC) {
                        plain.write(IAC); i += 2;
                    } else {
                        i += 2;
                    }
                } else {
                    plain.write(b); i++;
                }
            }
            String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
            for (String m : markers) if (s.contains(m)) return s;
        }
        return new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void writeLine(OutputStream out, String s) throws IOException {
        out.write((s + "\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String tail(String s) {
        String t = s.replace("\r", " ").replace("\n", " ").replace("\0", "").replaceAll("\\s+", " ").trim();
        if (t.length() > 100) t = t.substring(t.length() - 100);
        return t;
    }
}
