package com.car.talk;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * QNX root telnet 客户端（纯自研实现）。
 *
 * 原理（坦克400 实机验证，其它车型由 ChannelProbe 探测后写入 ChannelConfig）：
 *  1. QNX 侧默认 193.18.1.200:23 是标准 telnetd，root 无密码；
 *     换车型后地址/用户名/密码可在界面「车外通道」里探测并保存。
 *  2. telnet 握手：对服务端 DO 回 WONT、WILL 回 DONT（全部拒绝选项），
 *     daemon 即给出 login: 提示（此前回 WILL/SB 会卡死）
 *  3. 传输二进制：先 stty raw，再 dd bs=1 count=N 精确接收；
 *     WAV 数据中的 0xFF 必须转义为 0xFF 0xFF（标准 telnet IAC 转义）
 *  4. 播放：wave -a0:4 -p100 <path>
 *
 * 严格只做「送 WAV + wave 播放」，不碰系统分区、不覆盖任何系统音频、
 * 不 slay 任何进程、不引用任何第三方标识。
 */
public class QnxClient {
    private static final String TAG = "QnxClient";
    /* 默认地址保留在 ChannelConfig（坦克400 实车值），这里不再写死：
       换车型后地址/登录方式由「车外通道」探测决定。 */

    public static final String SHARE_DIR = "/usr/nfs_share/common/";

    // telnet 协议字节
    private static final int IAC = 0xFF, DONT = 0xFE, DO = 0xFD, WONT = 0xFC, WILL = 0xFB;
    private static final int SB = 0xFA, SE = 0xF0;

    private final String host;
    private final int port;
    private Socket sock;
    private InputStream in;
    private OutputStream out;
    /** 保存握手/命令阶段收到的明文，用于等待提示符 */
    private final ByteArrayOutputStream plain = new ByteArrayOutputStream();
    /** 每次传输/播放的唯一标记序号，防止 waitFor 命中上一次的残留回显 */
    private int uploadSeq = 0;

    public QnxClient() { this(ChannelConfig.host(), ChannelConfig.port()); }
    public QnxClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    /**
     * 连接并完成 telnet 握手 + root 登录。
     * 带重试：QNX telnetd 在快速重连时偶发提前断开（Broken pipe），重试 2 次。
     */
    public void connect() throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            close();
            try {
                connectOnce();
                return;
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "连接第 " + attempt + " 次失败: " + e.getMessage());
                if (attempt < 3) {
                    try { Thread.sleep(800 * attempt); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
        }
        throw new IOException("连接失败(" + host + ":" + port + "，重试3次): "
                + (last == null ? "" : last.getMessage()));
    }

    private void connectOnce() throws IOException {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 6000);
        sock.setSoTimeout(20000);
        in = sock.getInputStream();
        out = sock.getOutputStream();

        // 等 login:（个别车型直接给 root shell，没有 login 提示，这里先看一眼）
        if (!waitFor("login:", 25000)) {
            if (!waitFor("#", 500)) {
                String t = tail();
                throw new IOException("未收到 login 提示" + (t.isEmpty() ? "" : "：" + t));
            }
            Log.d(TAG, "telnet 直接进入 root shell");
            return;
        }
        // 车机用户名/密码可配置：坦克400 是 root 无密码，其它车型可能不同
        sendLine(ChannelConfig.user());
        if (!waitForAny(new String[]{"#", "Password:", "password:", "incorrect", "denied"}, 12000)) {
            throw new IOException("登录后无响应：" + tail());
        }
        String seen = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
        if (seen.contains("Password:") || seen.contains("password:")) {
            sendLine(ChannelConfig.pass());
            if (!waitFor("#", 12000)) {
                String t = tail();
                ChannelConfig.setHint("QNX 需要密码：" + t);
                throw new IOException("root 需要密码，当前密码不匹配"
                        + (t.isEmpty() ? "" : "（远端：" + t + "）"));
            }
        } else if (!seen.contains("#")) {
            String t = tail();
            ChannelConfig.setHint("登录被拒：" + t);
            throw new IOException("login 被拒绝" + (t.isEmpty() ? "" : "（远端：" + t + "）"));
        }
        ChannelConfig.setHint("");
        Log.d(TAG, "telnet root 登录成功 " + host + ":" + port);
    }

    /** 明文缓冲最后一段（去掉控制字符），用于把远端真实提示带给用户 */
    private String tail() {
        String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1)
                .replace("\r", " ").replace("\n", " ").replace("\0", "");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 120) s = s.substring(s.length() - 120);
        return s;
    }

    private boolean waitForAny(String[] markers, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        sock.setSoTimeout(600);
        try {
            while (System.currentTimeMillis() < deadline) {
                String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
                for (String m : markers) if (s.contains(m)) return true;
                try { pump(); } catch (java.net.SocketTimeoutException ignore) { }
            }
            return false;
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(20000);
        }
    }

    /**
     * 泵一次数据：解析 IAC 协商并回应（DO->WONT, WILL->DONT），
     * 普通字节累积到 plain 缓冲区。
     */
    private void pump() throws IOException {
        byte[] buf = new byte[4096];
        int n = in.read(buf);          // 阻塞读，最长 soTimeout
        if (n < 0) throw new IOException("连接已关闭");
        int i = 0;
        while (i < n) {
            int b = buf[i] & 0xFF;
            if (b == IAC) {
                if (i + 1 >= n) break; // IAC 被分包，简化处理（下一包会重来，概率极低）
                int cmd = buf[i + 1] & 0xFF;
                if (cmd == DO || cmd == DONT || cmd == WILL || cmd == WONT) {
                    if (i + 2 >= n) break;
                    int opt = buf[i + 2] & 0xFF;
                    // 全部拒绝：DO/DONT -> WONT, WILL/WONT -> DONT
                    if (cmd == DO || cmd == DONT) out.write(new byte[]{(byte) IAC, (byte) WONT, (byte) opt});
                    else out.write(new byte[]{(byte) IAC, (byte) DONT, (byte) opt});
                    out.flush();
                    i += 3;
                } else if (cmd == IAC) {
                    plain.write(IAC); i += 2;
                } else if (cmd == SB) {
                    // 跳过子选项直到 IAC SE
                    int j = i + 2;
                    while (j + 1 < n && !((buf[j] & 0xFF) == IAC && (buf[j + 1] & 0xFF) == SE)) j++;
                    i = j + 2;
                } else {
                    i += 2;
                }
            } else {
                plain.write(b); i++;
            }
        }
    }

    /** 等待明文缓冲区出现 marker（多次 pump） */
    public boolean waitFor(String marker, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        // 实时流式要求超时真正生效：把单次读压到 600ms，否则 pump 会阻塞到
        // connect() 设的 20s，deadline 形同虚设（wave 卡住时要等 20 秒才发现）。
        sock.setSoTimeout(600);
        try {
            while (System.currentTimeMillis() < deadline) {
                String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
                if (s.contains(marker)) return true;
                try {
                    pump();
                } catch (java.net.SocketTimeoutException e) {
                    s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
                    if (s.contains(marker)) return true;
                }
            }
            return false;
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(20000);
        }
    }

    public void sendLine(String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** 等待明文缓冲区出现两个 marker 之一（用于 wave 存活探测：ALIVE 或 DEAD 谁先到算谁）。 */
    public boolean waitForAny(String m1, String m2, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        sock.setSoTimeout(600);
        try {
            while (System.currentTimeMillis() < deadline) {
                String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
                if (s.contains(m1) || s.contains(m2)) return true;
                try { pump(); }
                catch (java.net.SocketTimeoutException e) {
                    s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
                    if (s.contains(m1) || s.contains(m2)) return true;
                }
            }
            return false;
        } finally {
            if (sock != null && !sock.isClosed()) sock.setSoTimeout(20000);
        }
    }

    /** 持续读，直到明文缓冲出现匹配正则的内容（返回全部明文） */
    private String waitForRegex(String regex, int timeoutMs) throws IOException {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(regex);
        long deadline = System.currentTimeMillis() + timeoutMs;
        sock.setSoTimeout(600);
        while (System.currentTimeMillis() < deadline) {
            String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
            if (p.matcher(s).find()) { sock.setSoTimeout(20000); return s; }
            try {
                pump();
            } catch (java.net.SocketTimeoutException e) {
                // 继续等
            }
        }
        sock.setSoTimeout(20000);
        return new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** 执行一条 shell 命令并等待其完成（靠返回的提示符判断） */
    public String exec(String cmd, int waitMs) throws IOException {
        plain.reset();
        sendLine(cmd);
        try { Thread.sleep(waitMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        // 尽量读干净
        long end = System.currentTimeMillis() + 800;
        while (System.currentTimeMillis() < end) {
            try { sock.setSoTimeout(200); pump(); }
            catch (java.net.SocketTimeoutException e) { break; }
        }
        sock.setSoTimeout(20000);
        return new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    // ------------------------------------------------------------------
    // 实时流式所需的最小底层 API（原批量链路完全不变，作为降级兜底）
    // ------------------------------------------------------------------

    /** 开始一次精确字节数的 raw 写入：切 raw → dd bs=1 count=N of=remote */
    public void beginRaw(int exactCount, String remote) throws IOException {
        clearPlain();
        String setup = "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; "
                     + "dd bs=1 count=" + exactCount + " of=" + remote + " 2>/dev/null";
        sendLine(setup);
        sleep(200);
    }

    /** 向当前 dd 写原始字节（调用方负责编码；不多发任何余量） */
    public void writeRaw(byte[] data, int off, int len) throws IOException {
        out.write(data, off, len);
        out.flush();
    }

    /** 等 dd 收完并恢复 tty，之后才能下普通 shell 命令 */
    public void endRaw(long settleMs) throws IOException {
        sleep(settleMs);
        clearPlain();
        sendLine("stty -icanon");
        sleep(120);
    }

    /** 只清空明文回显缓冲（等待唯一标记前调用） */
    public void resetInput() { plain.reset(); }

    /** socket 是否仍打开（只读状态判断，不发起 IO；真死连接由下一次命令异常触发重连）。 */
    public boolean isConnected() {
        try { return sock != null && !sock.isClosed() && sock.isConnected(); }
        catch (Throwable t) { return false; }
    }

    /** 读取远端文件的 POSIX cksum，读不到返回 -1 */
    public long remoteCksum(String path) throws IOException {
        drainInput();
        sendLine("cksum " + path);
        String out = waitForRegex("(\\d{8,10})\\s+\\d{3,7}\\s+\\S+", 4000);
        return parseCksum(out);
    }

    /**
     * 上传后立即播放一次（无「请走到车外」延迟、不连播 2 次）。
     * 预设音与实时链路降级都走这条；旧版的 5s + 2 遍是「等待非常长」的主因之一。
     */
    public void uploadAndPlayOnce(byte[] wav, Progress cb) throws IOException {
        String remote = SHARE_DIR + "car_talk.wav";
        upload(wav, remote, cb);
        if (cb != null) cb.onProgress("▶ 车外播放中");
        int playMs = (wav.length - 44) / 2 * 1000 / 8000;
        playTracked(remote, playMs);
    }

    /** 兼容旧调用名，行为改为「立即播一次」 */
    public void uploadAndPlay(byte[] wav, Progress cb) throws IOException {
        uploadAndPlayOnce(wav, cb);
    }

    /**
     * 循环播放：后台启动一次 wave 并返回其 PID（供 stopLoopWave 立即终止）。
     * 只用于车辆音效的 R 档循环；不 slay 任何系统进程，只 kill 自己启动的 wave PID。
     */
    public int startLoopWave(String remote) throws IOException {
        int n = ++uploadSeq;
        String mark = "CTLOOP_" + n + "_";
        resetInput();
        sendLine(buildLoopStartCommand(remote, n));
        if (!waitFor(mark, 4000)) throw new IOException("wave 启动标记超时");
        String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
        int idx = s.indexOf(mark);
        int pid = -1;
        if (idx >= 0) {
            int i = idx + mark.length();
            int j = i;
            while (j < s.length() && Character.isDigit(s.charAt(j))) j++;
            if (j > i) {
                try { pid = Integer.parseInt(s.substring(i, j)); } catch (Exception ignore) { }
            }
        }
        if (pid <= 0) throw new IOException("未解析到 wave PID");
        return pid;
    }

    /**
     * 等后台 wave 播完或最多等 waitMs（200ms 粒度），返回是否还活着。
     * 循环线程每 200ms 调一次，既能无缝接下一遍，也能在退出 R 档时 200ms 内停。
     */
    public boolean isLoopWaveAlive(int pid, int waitMs) throws IOException {
        int n = ++uploadSeq;
        String mark = "CTALIVE_" + n;
        int loops = Math.max(1, waitMs / 50);
        resetInput();
        sendLine(buildLoopAliveCommand(pid, n, loops));
        String alive = "CTALIVE_" + n, dead = "CTDEAD_" + n;
        if (!waitForAny(alive, dead, waitMs + 3000))
            throw new IOException("wave 存活探测超时");
        String s = new String(plain.toByteArray(), StandardCharsets.ISO_8859_1);
        return s.contains(alive);
    }

    /** 立即终止循环中的 wave（只 kill 自己启动的 PID）。 */
    public void stopLoopWave(int pid) throws IOException {
        int n = ++uploadSeq;
        String mark = "CTSTOP_" + n;
        resetInput();
        sendLine(buildLoopStopCommand(pid, n));
        waitFor(mark, 2000);
    }

    /* 循环播放的 shell 命令构造（抽成纯函数便于离线 sh -n 语法自检）。 */
    public static String loopRemote() { return SHARE_DIR + "car_talk_loop_r.wav"; }

    /** 车辆音效预载音源路径：按 kind（start/stop/P/R/N/D/M）分文件，避免互踩。 */
    public static String vsRemote(String kind) {
        return SHARE_DIR + "car_talk_vs_" + kind + ".wav";
    }

    public static String buildLoopStartCommand(String remote, int n) {
        return "/bin/wave " + WAVE_ARGS + " " + remote
                + " > /dev/null 2>&1 & echo CT\"\"LOOP_\"\"" + n + "_$!";
    }

    public static String buildLoopAliveCommand(int pid, int n, int loops) {
        return "i=0; while kill -0 " + pid + " 2>/dev/null && [ $i -lt " + loops
                + " ]; do sleep 0.05; i=$((i+1)); done; "
                + "if kill -0 " + pid + " 2>/dev/null; then echo CT\"\"ALIVE_\"\"" + n
                + "; else echo CT\"\"DEAD_\"\"" + n + "; fi";
    }

    public static String buildLoopStopCommand(int pid, int n) {
        return "kill " + pid + " 2>/dev/null; echo CT\"\"STOP_\"\"" + n;
    }

    /**
     * 播放一次并等到 wave 真正结束（靠 shell 完成标记，不靠 sleep 猜时间）。
     * 标记写成分段引号拼接，命令行回显里不会出现完整的标记串，避免 waitFor 假阳性。
     */
    public void playTracked(String remote, int playMs) throws IOException {
        int n = ++uploadSeq;
        resetInput();
        sendLine(buildPlayCommand(remote, n));
        if (!waitFor(playMark(n), Math.max(4000, playMs + 4000)))
            throw new IOException("wave 播放超时或连接中断");
    }

    // 命令串构造抽成纯函数，供 test/OfflineCheck.java 做 sh -n 语法检查
    public static String buildUploadSetup(int hexLen, String hexPath, String remote, int n) {
        String awk = "awk '{gsub(/[^0-9a-fA-F]/,\"\"); "
                   + "for(i=1;i<=length($0);i+=2) printf \"%c\", "
                   + "strtonum(\"0x\" substr($0,i,2))}' " + hexPath + " > " + remote;
        return "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; "
                + "dd bs=1 count=" + hexLen + " of=" + hexPath + " 2>/dev/null; "
                + awk + "; stty -icanon; echo CT\"\"OK_\"\"" + n;
    }

    /** 数据流结束标记：awk 见到这一整行就收尾，不需要精确字节数（与流式链路同款） */
    public static final String HEX_END = "CTEND";

    /**
     * 整段上传命令（快速版）：不经 dd，awk 直接从 stdin 读行、边读边还原，
     * 读到整行 CTEND 就退出。
     *
     * 为什么换掉 dd bs=1：dd 是「每字节一次 read」，96KB 的 hex 实测要 5 秒以上，
     * 3 秒预设音光传文件就 6 秒多（实车测到 RAWPLAY 总耗时 9.9 秒）。
     * awk 内部按块缓冲，同一份数据 200ms 级别。流式链路早就是这么干的，
     * 预设音/自定义 WAV 没理由还走老路。
     */
    public static String buildUploadSetupEof(String remote, int n) {
        String awk = "awk '/^" + HEX_END + "$/{exit} {gsub(/[^0-9a-fA-F]/,\"\"); "
                   + "for(i=1;i<=length($0);i+=2) printf \"%c\", "
                   + "strtonum(\"0x\" substr($0,i,2))}' > " + remote;
        return "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; "
                + awk + "; stty -icanon; echo CT\"\"OK_\"\"" + n;
    }

    /**
     * wave 的播放参数。`-f` 是 fragment size，wave 没有文档、help 也打不开，
     * 是穷举单字母选项 + `-i` 查设备能力试出来的。
     *
     * 关键：**不传 -f 时 wave 按 904ms 一个 frag 配设备**
     *（Frag Size 14464B、Frag Period 904000us @8kHz/16bit）。
     * 一片不足 904ms 的音频会被静音补满整个周期再关闭——实测 400ms 一片
     * 占用 950ms、其中 550ms 是静音，播放吞吐只有推流的 43%，
     * 队列只能不停丢片，车外听起来就是「响 0.4 秒停 0.55 秒」，又断又像失真。
     *
     * `-f 768` = 48ms 一个周期（设备 min_fragment_size 768）。
     * 传了之后同一片 400ms 音频只欠几十毫秒，分片也能重新缩短、延迟大幅下降。
     * 设备能力：min_fragment_size 768、max_buffer_size 260352、max_voices 1。
     *
     * 为什么不用更小的 384：实测 960ms 分片下 `-f 768` 每片开销 55~68ms、
     * `-f 384` 反而是 64~76ms —— 24ms 周期要把设备配成 113 个 frag，
     * 配置耗时涨了，尾部等待省下的那点还不够贴。768 是实测最优。
     */
    public static final String WAVE_ARGS = "-a0:4 -p100 -f 768";

    public static String buildPlayCommand(String remote, int n) {
        return "/bin/wave " + WAVE_ARGS + " " + remote + "; echo CT\"\"PLAY_\"\"" + n;
    }

    public static String okMark(int n) { return "CTOK_" + n; }
    public static String playMark(int n) { return "CTPLAY_" + n; }

    /**
     * 上传 WAV：先转成纯 ASCII 的 hex 文本送过去，再由 QNX 侧 awk 还原成二进制。
     *
     * 为什么不能直传二进制：telnet/pty 会吞掉数据里的控制字节与 0xFF(IAC)，
     * 导致 dd 收不满 count 而永久阻塞，之后的 stty / wave 命令全被当音频数据吞掉
     * —— 表现为「预设音正常、录音完全无声」。即使补余量让 dd 退出，中途丢的字节
     * 也会让 16bit PCM 高低字节错位，听起来就是嘈杂/听不清。
     *
     * hex 文本只含 0-9a-f 与换行，对这些字符 telnet/pty 完全透明；awk 里的
     * gsub 还会过滤掉补齐用的空格和任何杂字符，输出严格等于原始字节数。
     */
    public void upload(byte[] wav, String remote, Progress cb) throws IOException {
        try {
            uploadTracked(wav, remote, cb);
        } catch (IOException e) {
            Log.w(TAG, "标记同步上传失败，回退保守链路: " + e.getMessage());
            // dd 可能还卡在 raw 模式，旧连接直接丢弃重建
            close();
            connect();
            drainInput();
            uploadLegacy(wav, remote, cb);
        }
    }

    /**
     * 快链路：把 stty / awk / 完成标记串成**一条** shell 命令。
     * App 写完 hex 后只等一个 echo 标记，就知道 awk 已读满并还原完毕。
     * 旧链路的 sleep(12000)+sleep(5000) 是给 dd bs=1 的保守估计，不是通道物理极限。
     */
    private void uploadTracked(byte[] wav, String remote, Progress cb) throws IOException {
        byte[] hex = toHex(wav);
        int n = ++uploadSeq;
        String mark = okMark(n);

        String setup = buildUploadSetupEof(remote, n);
        resetInput();
        sendLine(setup);
        sleep(200);                       // 等 stty raw 生效、awk 起来

        if (cb != null) cb.onProgress("传输音频 (" + wav.length + " 字节)");
        // 分块 + 微节流：tty 输入队列有限，一次性灌 96KB 会丢字节（实车验证过）
        for (int i = 0; i < hex.length; i += 2048) {
            out.write(hex, i, Math.min(2048, hex.length - i));
            out.flush();
            sleep(3);
        }
        // 余量 + 结束行：awk 只在见到整行 CTEND 时退出，所以末尾必须换行。
        // 补的空格会被 gsub 过滤，不会写进 WAV。
        byte[] pad = new byte[128];
        java.util.Arrays.fill(pad, (byte) 0x20);
        out.write(pad);
        out.write('\n');
        out.write((HEX_END + "\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        out.flush();

        if (!waitFor(mark, Math.max(6000, hex.length / 20)))
            throw new IOException("awk 完成标记超时");

        // 校验：确实读到远端 cksum 且不符才判失败；读不到只记日志，不阻断播放
        try {
            drainInput();
            sendLine("cksum " + remote);
            String s = waitForRegex("(\\d{8,10})\\s+\\d{3,7}\\s+\\S+", 3000);
            long actual = parseCksum(s);
            long expected = posixCksum(wav);
            Log.w(TAG, "cksum 期望=" + expected + " 实际=" + actual
                    + (actual == expected ? " ✓完整" : (actual < 0 ? " (未读到)" : " ✗不符")));
            if (actual >= 0 && actual != expected)
                throw new IOException("cksum 不符，音频可能被破坏");
        } catch (IOException e) {
            throw e;                     // 连接断 / 校验不符 → 交由 upload() 回退保守链路
        } catch (Exception e) {
            Log.w(TAG, "cksum 诊断跳过: " + e.getMessage());
        }
        resetInput();
    }

    /** 已实车验证的保守链路（固定 sleep），仅作为快链路失败时的兜底 */
    private void uploadLegacy(byte[] wav, String remote, Progress cb) throws IOException {
        String hexPath = remote + ".hex";
        byte[] hex = toHex(wav);

        // 必须 bs=1：telnet 是字节流，dd 用大 bs 会把「短读」也计作一整块，
        // 实测 82KB 只收到 31KB。只有 bs=1 时 count 才等于精确字节数。
        clearPlain();
        String setup = "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; "
                     + "dd bs=1 count=" + hex.length + " of=" + hexPath + " 2>/dev/null";
        sendLine(setup);
        sleep(700);

        if (cb != null) cb.onProgress("传输音频 (" + wav.length + " 字节，约需 15 秒)");
        // hex 文本 + 1024 空格余量（保证 dd 必定收满退出；空格会被 awk 的 gsub 过滤）
        byte[] payload = new byte[hex.length + 1024];
        java.util.Arrays.fill(payload, (byte) 0x20);
        System.arraycopy(hex, 0, payload, 0, hex.length);
        for (int i = 0; i < payload.length; i += 2048) {
            out.write(payload, i, Math.min(2048, payload.length - i));
            out.flush();
            sleep(6);
        }
        out.flush();
        sleep(Math.max(12000, hex.length / 5000));
        clearPlain();
        sendLine("stty -icanon");
        sleep(300);

        // QNX 侧 awk 还原；gsub 过滤所有非 hex 字符（含补齐空格、CR）
        String awk = "awk '{gsub(/[^0-9a-fA-F]/,\"\"); "
                   + "for(i=1;i<=length($0);i+=2) printf \"%c\", "
                   + "strtonum(\"0x\" substr($0,i,2))}' " + hexPath + " > " + remote;
        clearPlain();
        sendLine(awk);
        sleep(5000);

        // cksum 校验：一致即表示音频 100% 保真
        try {
            drainInput();
            sendLine("cksum " + remote);
            String out = waitForRegex("(\\d{8,10})\\s+\\d{3,7}\\s+\\S+", 3000);
            long actual = parseCksum(out);
            long expected = posixCksum(wav);
            Log.w(TAG, "cksum 期望=" + expected + " 实际=" + actual
                    + (actual == expected ? " ✓完整" : " ✗不符"));
        } catch (Exception e) {
            Log.w(TAG, "cksum 诊断跳过: " + e.getMessage());
        }
    }

    /** 每字节转 2 位小写 hex，每 64 字节换行（awk 按行读，避免超长行） */
    public static byte[] toHex(byte[] wav) {
        StringBuilder sb = new StringBuilder(wav.length * 2 + wav.length / 32 + 4);
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < wav.length; i++) {
            int b = wav[i] & 0xFF;
            sb.append(digits[b >>> 4]).append(digits[b & 0x0F]);
            if ((i + 1) % 64 == 0) sb.append('\n');
        }
        if (wav.length % 64 != 0) sb.append('\n');
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** 清空 socket 中积压的回显数据（避免干扰后续命令结果读取） */
    public void drainInput() throws IOException {
        sock.setSoTimeout(120);
        int rounds = 0;
        while (rounds++ < 30) {
            try { pump(); }
            catch (java.net.SocketTimeoutException e) { break; }
        }
        sock.setSoTimeout(20000);
        plain.reset();
    }

    /**
     * 兜底：把 WAV 头 data size（offset 40, 4字节LE）改成实际文件大小-44，
     * 让 wave 不再报 "data size conflicts"。QNX 无脚本，用 printf 风格不行，
     * 改用 dd 从 App 发送 4 个修正字节写入 offset 40。
     */
    private void fixWavHeaderSize(String remote, long actualSize) throws IOException {
        if (actualSize < 44) return;
        int dataSize = (int) (actualSize - 44);
        byte[] d = new byte[]{
            (byte)(dataSize & 0xFF), (byte)((dataSize>>8)&0xFF),
            (byte)((dataSize>>16)&0xFF), (byte)((dataSize>>24)&0xFF)
        };
        clearPlain();
        sendLine("dd bs=1 count=4 seek=40 conv=notrunc of=" + remote + " 2>/dev/null");
        sleep(500);
        for (byte b : d) out.write(b & 0xFF);
        out.flush();
        sleep(800);
        Log.w(TAG, "已修正WAV头 data size=" + dataSize);
    }

    /** 单次上传：stty raw → dd 收 N 字节 → 恢复 tty */
    private void uploadOnce(byte[] safeWav, String remote, Progress cb) throws IOException {
        clearPlain();
        String setup = "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; "
                     + "dd bs=1 count=" + safeWav.length + " of=" + remote + " 2>/dev/null";
        sendLine(setup);
        sleep(700);

        if (cb != null) cb.onProgress("传输音频 (" + safeWav.length + " 字节)");
        for (int i = 0; i < safeWav.length; i++) {
            out.write(safeWav[i] & 0xFF);   // 已无 0xFF，直接写，不转义
            if ((i + 1) % 2048 == 0) { out.flush(); sleep(6); }
        }

        // 关键：多发 1024 个空格作为「字节余量」。
        // telnet/pty 会吞掉音频里的一小部分控制字节；若 dd 恰好吃不满 count 就会
        // 永久阻塞，之后的 stty / wave 命令全被当成音频数据吞掉 —— 表现为「录音后
        // 完全无声，预设音却正常」。有余量后 dd 必定收满退出，后续命令正常执行；
        // 多出的空格滞留在 tty 输入队列，shell 会当作命令前导空白忽略。
        // 思路来自 QNX 侧残留的 serve_put.sh（原软件用 cat > file 靠 EOF 结束，
        // 同样不依赖精确字节数）。
        byte[] pad = new byte[1024];
        java.util.Arrays.fill(pad, (byte) 0x20);
        out.write(pad);
        out.flush();

        // dd bs=1 较慢，留足时间写完
        sleep(Math.max(5000, safeWav.length / 4000));
        clearPlain();
        sendLine("stty -icanon");
        sleep(400);
    }

    /** POSIX cksum（与 QNX/Mac 的 cksum 一致） */
    public static long posixCksum(byte[] data) {
        long crc = 0;
        for (int i = 0; i < data.length; i++) crc = stepCksum(crc, data[i] & 0xFF);
        long len = data.length;
        while (len != 0) { crc = stepCksum(crc, (int) (len & 0xFF)); len >>>= 8; }
        return (~crc) & 0xFFFFFFFFL;
    }

    private static long stepCksum(long crc, int b) {
        crc ^= ((long) b) << 24;
        for (int i = 0; i < 8; i++) {
            crc = ((crc & 0x80000000L) != 0) ? ((crc << 1) ^ 0x04C11DB7L) & 0xFFFFFFFFL
                                             : (crc << 1) & 0xFFFFFFFFL;
        }
        return crc;
    }

    /** 解析 cksum 回显 "<checksum> <size> <path>" 中的校验和 */
    private static long parseCksum(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{1,10})\\s+\\d+\\s+\\S+").matcher(text);
        long last = -1;
        while (m.find()) {
            try { last = Long.parseLong(m.group(1)); } catch (NumberFormatException e) {}
        }
        return last;
    }

    /** 播放指定 WAV，可指定次数与间隔（对比试听用） */
    public void play(String remote, int times, int gapMs) throws IOException {
        for (int i = 0; i < times; i++) {
            sendLine("/bin/wave " + WAVE_ARGS + " " + remote);
            if (i < times - 1) sleep(gapMs);
        }
        Log.d(TAG, "wave 播放已下发(" + times + "次) " + remote);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void clearPlain() {
        plain.reset();
        // 吞掉可能残留的输入
    }

    public void close() {
        if (sock != null) { try { sock.close(); } catch (IOException e) {} sock = null; }
        in = null; out = null;
        plain.reset();
    }

    public interface Progress {
        void onProgress(String msg);
    }
}
