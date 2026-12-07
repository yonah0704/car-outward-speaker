package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 本机 ADB 客户端：车外喊话 App 直连本车的 adbd（127.0.0.1:5555 / 本机 IP:5555），
 * 用自己的 RSA 密钥对做认证后执行 shell 命令（pm enable / disable ICCOA 等）。
 *
 * 为什么需要它（2026-12-05 实车定稿）：
 *   · 普通 App 切换其它包的启用状态需要 signature|privileged 权限，实测必失败；
 *   · 车机 ROM 的「应用信息」页有缺陷：停用后的应用只显示灰「停用」，
 *     没有「启用」按钮（标准 Android 会切换），所以页面里的「去启用」是死路；
 *   · 但这套 ROM 的 adbd 支持标准授权流程：新密钥发过去会弹
 *     UsbDebuggingActivity（允许 USB 调试），用户点允许后本连接通过。
 *
 * ⚠ 授权弹窗风暴（2026-12-05 用户实测）：本 ROM 的「一律允许」勾了也不持久化，
 *   授权只对【当前这一条 TCP 连接】生效——每开一条新连接就弹一次框。
 *   因此本类改为【全 App 共享一条多路复用长连接】：
 *   · 一条 socket 上按 ADB 协议的 localId/remoteId 多路复用（CNXN/AUTH 之后
 *     OPEN/OKAY/WRTE/CLSE 带流 id），logcat 监视流与一次性 pm 命令并存；
 *   · 认证入口单飞：全局锁内连接+认证，同一时刻最多弹一个授权框，
 *     其它调用方阻塞等待复用同一条连接；
 *   · 认证失败（用户没来得及点允许）后全局退避 60 秒，期间所有调用
 *     快速失败并提示看屏幕，绝不换 IP/重连连环弹窗；
 *   · 只有 socket 连不上（ConnectException）才换下一个本机 IP 重试。
 *
 * 协议实现只覆盖本场景需要的子集：CNXN/AUTH(TOKEN/SIGNATURE/RSAPUBLICKEY)/
 * OPEN/READY(OKAY)/WRTE/OKAY/CLSE。
 */
public final class LocalAdb {
    private static final String TAG = "CarTalkLocalAdb";
    /* 常量 = ASCII 命令字按小端解释的 int（与 Python/adb 主机端一致）：
       "CNXN"→0x4e584e43  "AUTH"→0x48545541  "OPEN"→0x4e45504f
       "OKAY"→0x59414b4f  "WRTE"→0x45545257  "CLSE"→0x45534c43 */
    private static final int CNXN = 0x4e584e43;   // "CNXN"
    private static final int AUTH = 0x48545541;   // "AUTH"
    private static final int OPEN = 0x4e45504f;   // "OPEN"
    private static final int WRTE = 0x45545257;   // "WRTE"
    private static final int OKAY = 0x59414b4f;   // "OKAY"
    private static final int CLSE = 0x45534c43;   // "CLSE"
    private static final int A_VERSION = 0x01000001;
    private static final int MAX_PAYLOAD = 256 * 1024;
    /** AUTH 类型：1=TOKEN(设备发 token 要签名) 2=SIGNATURE 3=RSAPUBLICKEY */
    private static final int AUTH_TOKEN = 1, AUTH_SIGN = 2, AUTH_PUBKEY = 3;

    private static final String SP = "cartalk_adbkey", K_PRIV = "priv", K_PUB = "pub";
    private static KeyPair pair;
    private static final Object KEY_LOCK = new Object();

    /** 全 App 唯一一条已认证连接；所有命令/流共用（见类注释：授权不持久化，
        多一条连接就多弹一次框）。 */
    private static AdbConn conn;
    private static final Object CONN_LOCK = new Object();
    /** 认证失败后的全局退避：到点之前所有调用快速失败，等用户点完屏幕授权。 */
    private static volatile long authFailUntil;
    /** 公钥已发出、正在等车机屏幕点「允许USB调试」。UI 据此区分「等待授权」和「离线」。 */
    private static volatile boolean authPending;

    private LocalAdb() { }

    /** 是否正有一条连接停在屏幕授权框（用户点允许后它会直接认证成功） */
    public static boolean isAuthPending() { return authPending; }

    /* ---------------- 密钥管理 ---------------- */

    private static KeyPair keys(Context ctx) throws Exception {
        synchronized (KEY_LOCK) {
            if (pair != null) return pair;
            SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String p8 = sp.getString(K_PRIV, null);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            if (p8 != null) {
                pair = new KeyPair(
                        kf.generatePublic(new X509EncodedKeySpec(
                                Base64.decode(sp.getString(K_PUB, ""), Base64.DEFAULT))),
                        kf.generatePrivate(new PKCS8EncodedKeySpec(
                                Base64.decode(p8, Base64.DEFAULT))));
            } else {
                KeyPairGenerator kg = KeyPairGenerator.getInstance("RSA");
                kg.initialize(2048);
                pair = kg.generateKeyPair();
                sp.edit()
                  .putString(K_PRIV, Base64.encodeToString(
                          pair.getPrivate().getEncoded(), Base64.NO_WRAP))
                  .putString(K_PUB, Base64.encodeToString(
                          pair.getPublic().getEncoded(), Base64.NO_WRAP))
                  .apply();
                Log.w(TAG, "已生成本机 ADB 密钥对（等待车机屏幕授权一次）");
            }
            return pair;
        }
    }

    /* ---------------- 对外入口 ---------------- */

    /**
     * 在共享长连接上执行一条 shell 命令，返回完整输出。
     * 未授权时车机屏幕会弹「允许USB调试」，用户点允许后本调用直接成功。
     */
    public static String run(Context ctx, String shellCmd) throws IOException {
        return run0(ctx, shellCmd, true);
    }

    /** 高频轮询用的静默版（如每 2 秒查输入法状态），不把 dumpsys 全量输出刷进日志 */
    public static String runQuiet(Context ctx, String shellCmd) throws IOException {
        return run0(ctx, shellCmd, false);
    }

    private static String run0(Context ctx, String shellCmd, boolean log) throws IOException {
        StreamConn st = stream(ctx, shellCmd);
        try {
            String out = st.readAll();
            if (log) {
                Log.w(TAG, "adb shell(" + shellCmd + ") 完成: "
                        + (out.length() > 200 ? out.substring(0, 200) + "…" : out));
            }
            return out;
        } finally {
            st.close();
        }
    }

    /**
     * 在共享长连接上开一条持续输出的 shell 流（如 logcat 监视），
     * 成功后调用 {@link StreamConn#pump} 阻塞消费。调用方负责 close()
     * （只关这条流，共享连接本身保活）。
     */
    public static StreamConn stream(Context ctx, String shellCmd) throws IOException {
        return get(ctx).open(shellCmd);
    }

    /** 取共享连接；断了就重建（重建期间全局锁保证最多弹一个授权框）。 */
    private static AdbConn get(Context ctx) throws IOException {
        synchronized (CONN_LOCK) {
            long now = System.currentTimeMillis();
            if (authFailUntil > now) {
                throw new IOException("等车机屏幕授权（请点「允许USB调试」），"
                        + ((authFailUntil - now) / 1000 + 1) + " 秒后自动重试");
            }
            if (conn != null && conn.alive) return conn;
            if (conn != null) { conn.shutdown(); conn = null; }
            conn = connect(ctx);
            return conn;
        }
    }

    /** 连接地址：127.0.0.1 优先，其次本机 wlan/eth IP */
    private static java.util.List<String> hosts(Context ctx) {
        java.util.List<String> list = new java.util.ArrayList<>();
        list.add("127.0.0.1");
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                Enumeration<InetAddress> addrs = nis.nextElement().getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
                        list.add(a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignore) { }
        return list;
    }

    /**
     * 建立一条连接并完成认证。只有「socket 连不上」才换下一个 IP；
     * 认证/协议层失败直接抛——换地址等于再弹一次授权框，正是弹窗风暴的根源。
     */
    private static AdbConn connect(Context ctx) throws IOException {
        KeyPair kp;
        try {
            kp = keys(ctx);
        } catch (Exception e) {
            throw new IOException("生成/读取 ADB 密钥失败: " + e);
        }
        java.net.ConnectException last = null;
        for (String host : hosts(ctx)) {
            try {
                return connectHost(kp, host);
            } catch (java.net.ConnectException ce) {
                Log.w(TAG, "adbd 经 " + host + " 连不上，换下一个地址");
                last = ce;
            }
        }
        authFailUntil = System.currentTimeMillis() + 15_000L;
        throw last != null ? last : new IOException("无法连接本机 adbd");
    }

    private static AdbConn connectHost(KeyPair kp, String host) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new java.net.InetSocketAddress(host, 5555), 3000);
            s.setSoTimeout(3000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            auth(kp, s, in, out);
            authPending = false;
            authFailUntil = 0;
            AdbConn c = new AdbConn(s, in, out);
            c.startReader();
            Log.w(TAG, "本机 adb 共享长连接已建立（" + host + "）");
            return c;
        } catch (IOException e) {
            authPending = false;
            try { s.close(); } catch (IOException ignore) { }
            throw e;
        }
    }

    /* ---------------- 协议（帧收发） ---------------- */

    private static void send(OutputStream os, int cmd, int a0, int a1, byte[] data)
            throws IOException {
        int magic = cmd ^ 0xffffffff;
        long sum = 0;
        for (byte b : data) sum += (b & 0xff);
        os.write(i32(cmd)); os.write(i32(a0)); os.write(i32(a1));
        os.write(i32(data.length)); os.write(i32((int) (sum & 0xffffffffL)));
        os.write(i32(magic));
        if (data.length > 0) os.write(data);
        os.flush();
    }

    private static byte[] i32(int v) {
        return new byte[]{(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
    }

    private static int[] recvHead(InputStream is) throws IOException {
        byte[] h = readFully(is, 24);
        int[] m = new int[]{r32(h, 0), r32(h, 4), r32(h, 8), r32(h, 12)};
        /* 防错位：合法包长度不可能超过我们声明的 maxdata 太多，
           真读到离谱长度说明流已经错位，宁可报错也别去分配几个 G */
        if (m[3] < 0 || m[3] > MAX_PAYLOAD) throw new IOException("协议错位 dlen=" + m[3]);
        return m;
    }

    private static byte[] readFully(InputStream is, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = is.read(b, off, n - off);
            if (r < 0) throw new IOException("adb 连接被关闭");
            off += r;
        }
        return b;
    }

    private static int r32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    /** AUTH RSAPUBLICKEY：X.509 DER 的 base64 + " 名字\0"（本 ROM 实测接受此格式） */
    private static void sendPubKey(OutputStream out, KeyPair kp) throws IOException {
        String b64 = Base64.encodeToString(kp.getPublic().getEncoded(), Base64.NO_WRAP);
        send(out, AUTH, AUTH_PUBKEY, 0, (b64 + " car-talk\0").getBytes());
    }

    /**
     * 握手 + 认证（可能要等屏幕点允许，最多 30 秒）。
     * 设备拒签名后会重发 AUTH TOKEN——此时改发公钥触发屏幕授权框。
     * 每条消息在循环里只读一次、按类型分发，绝不复用旧消息头
     * （否则用户点允许后 CNXN 头会被当 payload 吃掉，协议错位）。
     * 超时未授权 → 全局退避 60 秒（期间所有调用快速失败），绝不连环弹框。
     */
    private static void auth(KeyPair kp, Socket s, InputStream in, OutputStream out)
            throws IOException {
        send(out, CNXN, A_VERSION, MAX_PAYLOAD, new byte[0]);
        int[] m = recvHead(in);
        if (m[0] != CNXN && m[0] != AUTH) throw new IOException("握手异常 cmd=" + m[0]);
        boolean signed = false, pubSent = false;
        /* 2026-12-07：原先 30 秒就关 socket 导致「用户点了允许，但连接已经被
           我们关掉」——点完仍显示离线、60 秒退避期内松手照旧失效。
           本 ROM 授权只对当前连接有效，所以这里保持同一条 socket 等 5 分钟，
           用户什么时候点允许，这条连接什么时候立刻认证成功，不用重连/重弹框。 */
        long deadline = System.currentTimeMillis() + 300_000L;
        while (true) {
            if (m[0] == CNXN) {              // 认证通过（或免认证）
                if (m[3] > 0) readFully(in, m[3]);   // CNXN 自带 banner，读掉
                return;
            }
            if (m[0] != AUTH) throw new IOException("认证异常 cmd=" + m[0]);
            byte[] payload = m[3] > 0 ? readFully(in, m[3]) : new byte[0];
            if (m[1] == AUTH_TOKEN) {
                if (!signed) {
                    send(out, AUTH, AUTH_SIGN, 0, sign(kp.getPrivate(), payload));
                    signed = true;
                } else if (!pubSent) {
                    sendPubKey(out, kp);
                    pubSent = true;
                    authPending = true;
                    Log.w(TAG, "密钥未授权：已发公钥，等车机屏幕弹「允许USB调试」(最长5分钟)…");
                }
                // pubSent 后仍收到 TOKEN = 用户还没点允许，继续等
            } else {                          // SIGNATURE/PUBKEY 类回应，统一发公钥
                sendPubKey(out, kp);
                pubSent = true;
                authPending = true;
            }
            s.setSoTimeout(3000);
            try {
                m = recvHead(in);
            } catch (IOException te) {
                if (System.currentTimeMillis() > deadline) {
                    if (pubSent) {
                        // 5 分钟都没点：关掉这条 socket，全局退避 60 秒
                        authPending = false;
                        authFailUntil = System.currentTimeMillis() + 60_000L;
                        throw new IOException("等车机屏幕授权超时：请点「允许USB调试」"
                                + "（本 ROM「一律允许」不持久化，换新连接还要再点一次）");
                    }
                    throw new IOException("adb 握手超时");
                }
                m = new int[]{AUTH, AUTH_TOKEN, 0, 0};   // 超时继续轮询，无 payload
                continue;
            }
        }
    }

    private static byte[] sign(PrivateKey priv, byte[] token) throws IOException {
        try {
            Signature sg = Signature.getInstance("SHA1withRSA");
            sg.initSign(priv);
            sg.update(token);
            return sg.sign();
        } catch (Exception e) {
            throw new IOException("签名失败: " + e);
        }
    }

    /* ---------------- 多路复用共享连接 ---------------- */

    /**
     * 一条已认证 socket 上复用多条 shell 流：读者线程收帧按 arg1(本端流 id)
     * 分发，写端按流发 OPEN/WRTE/OKAY/CLSE。任一流异常不影响其它流；
     * 整条连接断了则所有流失败、下次调用重建（可能再弹一次授权框）。
     */
    private static final class AdbConn {
        final Socket s;
        final InputStream in;
        final OutputStream out;
        final Map<Integer, StreamConn> streams = new HashMap<Integer, StreamConn>();
        final Object sendLock = new Object();
        volatile boolean alive = true;
        int nextId = 1;

        AdbConn(Socket s, InputStream in, OutputStream out) {
            this.s = s; this.in = in; this.out = out;
        }

        void startReader() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() { readerLoop(); }
            }, "LocalAdbReader");
            t.setDaemon(true);
            t.start();
        }

        /** 打开一条 shell 流：OPEN → 等设备 OKAY（10 秒）→ 可用。 */
        StreamConn open(String cmd) throws IOException {
            StreamConn st;
            int id;
            synchronized (streams) {
                if (!alive) throw new IOException("adb 共享连接已断开");
                id = nextId++;
                st = new StreamConn(this, id);
                streams.put(id, st);
            }
            try {
                send(OPEN, id, 0, ("shell:" + cmd + "\0").getBytes());
                if (!st.awaitOk(10_000)) {
                    st.close();
                    throw new IOException(st.error != null ? st.error : "adb 打开流超时");
                }
                return st;
            } catch (IOException e) {
                drop(id);
                throw e;
            } catch (InterruptedException ie) {
                drop(id);
                throw new IOException("打开 adb 流被中断");
            }
        }

        void send(int cmd, int a0, int a1, byte[] data) throws IOException {
            if (!alive) throw new IOException("adb 共享连接已断开");
            synchronized (sendLock) {
                LocalAdb.send(out, cmd, a0, a1, data);
            }
        }

        void drop(int id) {
            synchronized (streams) { streams.remove(id); }
        }

        private void readerLoop() {
            try {
                s.setSoTimeout(0);   // 流模式：无数据也一直等
                while (alive) {
                    int[] m = recvHead(in);
                    byte[] data = m[3] > 0 ? readFully(in, m[3]) : new byte[0];
                    // 设备帧：arg0 = 设备侧流 id，arg1 = 本端流 id
                    StreamConn st;
                    synchronized (streams) { st = streams.get(m[2]); }
                    if (m[0] == WRTE) {
                        if (st != null) st.push(data);
                        // 确认帧：arg0 = 本端流 id（绝不能写死 1——旧单流代码的遗产，
                        // 写错的确认会被 adbd 路由到 arg0 对应的其它流上（本端流 1 =
                        // logcat 监视流），协议错乱后 adbd 会把 logcat 流关掉，
                        // 这就是「pm 命令一跑完松手监视就失效」的根因）
                        try { send(OKAY, st != null ? st.id : m[2], m[1], new byte[0]); }
                        catch (IOException ignore) { }
                    } else if (m[0] == OKAY) {
                        if (st != null) st.okay(m[1]);   // arg0 = 设备侧 id（以后 CLSE 用）
                    } else if (m[0] == CLSE) {
                        if (st == null) {
                            Log.w(TAG, "设备关闭未知流 arg0=" + m[1] + " arg1=" + m[2]);
                        } else {
                            st.deviceClosed();
                        }
                    }
                    // 其它（CNXN banner 等）忽略
                }
            } catch (Throwable t) {
                fail(t);
            }
        }

        void fail(Throwable t) {
            if (!alive) return;
            alive = false;
            Log.w(TAG, "adb 共享连接断开: " + t);
            java.util.List<StreamConn> all;
            synchronized (streams) {
                all = new java.util.ArrayList<StreamConn>(streams.values());
                streams.clear();
            }
            for (StreamConn st : all) st.failed("adb 连接断开: " + t);
            try { s.close(); } catch (IOException ignore) { }
        }

        void shutdown() {
            alive = false;
            try { s.close(); } catch (IOException ignore) { }
        }
    }

    /* ---------------- 单条 shell 流 ---------------- */

    /** 逐行输出回调 */
    public interface LineSink { void onLine(String line); }

    /**
     * 共享连接上的一条 shell 流；pump() 阻塞逐行回调（logcat 监视），
     * readAll() 收完整输出（一次性命令），close() 只关本条流。
     */
    public static final class StreamConn {
        final AdbConn conn;
        final int id;
        volatile int remoteId;
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<byte[]>();
        volatile boolean opened, closed, deviceClosed;
        volatile String error;
        final CountDownLatch okLatch = new CountDownLatch(1);

        StreamConn(AdbConn conn, int id) {
            this.conn = conn; this.id = id;
        }

        void okay(int rid) {
            remoteId = rid;
            opened = true;
            okLatch.countDown();
        }

        void deviceClosed() {
            deviceClosed = true;
            closed = true;
            okLatch.countDown();
            q.offer(new byte[0]);           // 唤醒阻塞中的 pump/readAll
        }

        void failed(String msg) {
            error = msg;
            closed = true;
            okLatch.countDown();
            q.clear();
            q.offer(new byte[0]);
        }

        void push(byte[] b) {
            if (!closed && b.length > 0) q.offer(b);
        }

        boolean awaitOk(long ms) throws InterruptedException {
            return okLatch.await(ms, TimeUnit.MILLISECONDS) && opened;
        }

        /**
         * 阻塞泵：把流里的完整行逐个交给 sink，直到设备关流（正常返回）、
         * 连接断开/被关闭（抛 IOException）。
         */
        public void pump(LineSink sink) throws IOException {
            StringBuilder buf = new StringBuilder();
            try {
                while (!closed) {
                    byte[] b = q.poll(1, TimeUnit.SECONDS);
                    if (b == null) continue;
                    if (b.length == 0) break;   // 结束标记
                    buf.append(new String(b, "UTF-8"));
                    int nl;
                    while ((nl = buf.indexOf("\n")) >= 0) {
                        String line = buf.substring(0, nl);
                        buf.delete(0, nl + 1);
                        sink.onLine(line);
                    }
                }
            } catch (InterruptedException ie) {
                throw new IOException("adb 流被中断");
            }
            if (error != null && !deviceClosed) throw new IOException(error);
        }

        /** 收完这条流直到设备关流，返回全部输出（一次性命令用）。 */
        String readAll() throws IOException {
            StringBuilder sb = new StringBuilder();
            long deadline = System.currentTimeMillis() + 60_000L;
            try {
                while (!closed) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) throw new IOException("adb 命令超时（60 秒无响应）");
                    byte[] b = q.poll(Math.min(left, 1000), TimeUnit.MILLISECONDS);
                    if (b == null) continue;
                    if (b.length == 0) break;
                    sb.append(new String(b, "UTF-8"));
                }
            } catch (InterruptedException ie) {
                throw new IOException("adb 命令被中断");
            }
            if (error != null && !deviceClosed) throw new IOException(error);
            return sb.toString().trim();
        }

        /** 关闭本条流（共享连接保活，别的流不受影响）。 */
        public void close() {
            closed = true;
            q.clear();
            q.offer(new byte[0]);
            try {
                conn.send(CLSE, id, remoteId, new byte[0]);
            } catch (IOException ignore) { }
            conn.drop(id);
        }
    }
}
