package com.car.talk;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 实时车外喊话会话（纯自研，只做「车内麦克风 → QNX 车外喇叭」）。
 *
 * 形态：按住期间分片连续送，约 1 秒后车外开始同步播，按住期间持续，松手收尾即停。
 *
 * 与上一版「单连接逐片串行」的根本区别——**双连接并行**：
 *   连接 U（上传）：stty raw; dd 收 hex; awk 还原; echo 完成标记  ← 一条命令搞定
 *   连接 P（播放）：wave live_N.wav; rm; echo 完成标记
 * 上传第 N+1 片与播放第 N 片同时进行，单片周期从
 *   「传输 + 还原 + 播放」降为 max(传输+还原, 播放)，才可能跟上 400ms 的分片节奏。
 * 若 QNX telnetd 不接受第二个并发连接，自动退回单连接串行（仍能正常工作，只是间隙大些）。
 *
 * 同步一律用 QNX 侧 echo 出的唯一标记，不靠固定 sleep 猜时间。
 * 标记写成 shell 引号拼接（CT""OK_""3），命令行回显里不会出现完整标记串，避免 waitFor 假阳性。
 *
 * 编码策略：
 *   HEX    —— 已实车验证 100% 保真（WAV→十六进制文本→QNX awk 还原），默认
 *   ESCAPE —— 紧凑 telnet 转义（FF→FF FF、0D→0D 00），数据量约 1.2x，
 *             **尚未实车验证**，由 USE_FAST_ESCAPE 开关控制，start() 先探针自检，
 *             不通过自动保持 HEX。
 */
public class LiveTalk {
    private static final String TAG = "LiveTalk";

    // ====== 可调参数（改天实车按 实时喊话设计.md 第 1 组量测后调整）======
    /** 紧凑转义开关：探针自检通过才真正启用，未验证前保持 false */
    public static final boolean USE_FAST_ESCAPE = false;
    /**
     * 采集/播放采样率。页面（WebView 录音）固定按 16 kHz 编码分片，
     * 原生 AudioRecord 也跟这个常量走。8 kHz 是上一版实车验证过的值，
     * 若上车发现 16 kHz 的 WAV 不出声，改回 8000 即可（其余代码不用动）。
     */
    /** 实车验证：wave 收 16kHz 文件车外无声，8kHz 清晰。推流统一 8kHz。 */
    public static final int SAMPLE_RATE = 8000;
    /**
     * 分片时长上界，必须同时满足两件事：
     *  1. 是 wave `-f 768`（48ms）缓冲周期的整数倍 —— 960 = 20 × 48；
     *  2. 不要短到让「每片一次 wave 启停」的固定开销占比过大。
     * 页面实际发两档：首片 480ms（求快出声）、之后 960ms（摊薄空洞）。
     * 这里存最长的一档，只用于超时与队列等待的上界计算。
     */
    public static final int CHUNK_MS = 960;
    /** 流水线队列上界，积压时丢最旧分片（保实时、不越拖越久） */
    public static final int MAX_QUEUE = 3;
    private static final int PAD = 128;
    private static final String DIR = QnxClient.SHARE_DIR;
    private static final Integer END = -1;
    /**
     * 播放队列元素。必须带上本片的真实音频时长：
     * 无缝模式下靠它推进「下一片该在什么时刻发出播放命令」的时间表，
     * 首片 480ms、后续 960ms 不一样，不能用一个常量代替。
     */
    private static final class Piece {
        final int n, durMs;
        Piece(int n, int durMs) { this.n = n; this.durMs = durMs; }
    }
    private static final Piece END_PIECE = new Piece(END, 0);
    /** 收尾清理命令的回执标记，拆字写以免命令行回显造成假阳性 */
    private static final String OK_IDLE = "CTIDLE";
    // ====================================================================

    public static final int MODE_LIVE_HEX = 1;
    public static final int MODE_LIVE_ESCAPE = 2;

    // ===== 连接预热池 =====
    // 实车量到：一次会话建立两条 telnet 连接要 2.7 秒，而用户在按下后 0.6 秒就松手，
    // 结果一片都没推出去。所以连接要跨会话复用——开机（或界面加载）时就建好挂着，
    // 用户按下直接拿来用，只花一次 echo 探测（约 100ms）。
    private static final Object POOL = new Object();
    private static QnxClient poolUp, poolPl, poolPl2;
    private static long poolUpAt = 0, poolPlAt = 0, poolPl2At = 0;
    private static Thread warmThread;

    /** 界面加载后调用：后台先把三条 telnet 连接建好（1 上传 + 2 播放） */
    public static void warmup() {
        synchronized (POOL) {
            if (warmThread != null && warmThread.isAlive()) return;
            if (poolUp != null && poolPl != null && poolPl2 != null) return;
            warmThread = new Thread(new Runnable() {
                @Override public void run() { warmRun(); }
            }, "cartalk-warmup");
            warmThread.start();
        }
    }

    /**
     * 三条连接并行建立。串行建要 4 秒，并行只要 1.4 秒；
     * 连接在锁外建、只在赋值时持锁，避免和 take() 互相阻塞。
     */
    private static void warmRun() {
        long t0 = System.currentTimeMillis();
        boolean[] need = new boolean[3];
        synchronized (POOL) {
            need[0] = poolUp == null;
            need[1] = poolPl == null;
            need[2] = poolPl2 == null;
        }
        final Object lock = new Object();
        final QnxClient[] got = new QnxClient[3];
        Thread[] ts = new Thread[3];
        for (int i = 0; i < 3; i++) {
            if (!need[i]) continue;
            final int idx = i;
            ts[i] = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        QnxClient c = new QnxClient();
                        c.connect();
                        c.drainInput();
                        synchronized (lock) { got[idx] = c; }
                    } catch (Exception e) {
                        Log.w(TAG, "预热连接[" + idx + "]失败: " + e.getMessage());
                    }
                }
            }, "cartalk-warm-" + i);
            ts[i].start();
        }
        for (int i = 0; i < 3; i++) {
            if (ts[i] == null) continue;
            try { ts[i].join(9000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        synchronized (POOL) {
            long now = System.currentTimeMillis();
            if (got[0] != null && poolUp == null) { poolUp = got[0]; poolUpAt = now; got[0] = null; }
            if (got[1] != null && poolPl == null) { poolPl = got[1]; poolPlAt = now; got[1] = null; }
            if (got[2] != null && poolPl2 == null) { poolPl2 = got[2]; poolPl2At = now; got[2] = null; }
        }
        for (int i = 0; i < 3; i++) if (got[i] != null) got[i].close();
        Log.w(TAG, "通道预热完成 上传=" + (poolUp != null) + " 播放A=" + (poolPl != null)
                + " 播放B=" + (poolPl2 != null) + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
    }

    /** 取一条连接：kind 0=上传 1=播放A 2=播放B。池里的连接只按探活结果决定去留，能回就一直复用 */
    private static QnxClient take(int kind) throws IOException {
        for (int round = 0; round < 2; round++) {
            QnxClient c = null;
            Thread w;
            synchronized (POOL) {
                if (kind == 0)      { c = poolUp;  poolUp = null;  }
                else if (kind == 1) { c = poolPl;  poolPl = null;  }
                else                { c = poolPl2; poolPl2 = null; }
                w = warmThread;
            }
            if (c != null) {
                // 只认探活结果：还活着就用，不回就丢弃重建
                if (ping(c)) return c;
                c.close();
                break;
            }
            // 池还空、预热正在跑：等它建完再用，别自己也去握手（否则一次按下建四条）
            if (w == null || !w.isAlive()) break;
            try { w.join(4500); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        QnxClient n = new QnxClient();
        n.connect();
        n.drainInput();
        return n;
    }

    /** 还回池里，下次按下就不用再握手。状态脏的连接由调用方直接 close，不走这里 */
    private static void giveBack(QnxClient c, int kind) {
        if (c == null) return;
        synchronized (POOL) {
            long now = System.currentTimeMillis();
            if (kind == 0)      { poolUp = c;  poolUpAt = now;  }
            else if (kind == 1) { poolPl = c;  poolPlAt = now;  }
            else                { poolPl2 = c; poolPl2At = now; }
        }
    }

    /** 探活：标记拆成 CTW""ARM，命令行回显里不会出现完整串，只认真实输出。
     *  超时压到 600ms：QNX 本地回环的 echo 正常几十毫秒就回，
     *  超时只代表连接真死了，没必要再等 1.2 秒拖慢起播。 */
    private static boolean ping(QnxClient c) {
        try {
            c.resetInput();
            c.sendLine("echo CTW\"\"ARM");
            boolean ok = c.waitFor("CTWARM", 600);
            c.resetInput();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    /** 单个分片的 PCM 字节数（16bit 单声道） */
    public static int chunkBytes() {
        return SAMPLE_RATE * CHUNK_MS / 1000 * 2;
    }

    private volatile QnxClient up;        // 上传 + 还原
    private volatile QnxClient pl;        // 播放连接 A（时间表模式：两条轮转）
    private volatile QnxClient pl2;       // 播放连接 B
    private volatile boolean seamless = false;   // 双播放连接时间表预启动是否生效
    /** 下一片应该「发出播放命令」的绝对时刻（收尾清理时用来估算最后一片播完的时刻） */
    private volatile long nextLaunchAt = 0;
    /**
     * 上一片播放命令**真正发出的时刻**与它的音频时长。
     *
     * 时间表按理想节奏推进，但分片会因上传抖动而晚到（实车实测晚 300~500ms）。
     * 一旦落后，原来「wait<0 就直接发、落后量原封不动传给下一片」会让后面连续
     * 几片都按「实际到达间隔」发出 —— 实测掉到 873ms，比音频 960ms 短 87ms，
     * 两个后台 wave 在 QNX 上叠着播，就是用户说的「紧贴着叠一下 / 重复」。
     * 这两个值给相邻命令间隔兜底，物理上杜绝重叠。
     */
    private volatile long lastLaunchAt = 0;
    private volatile int lastDurMs = 0;
    private volatile int plTurn = 0;
    private volatile BlockingQueue<Piece> ready;
    private volatile Thread playThread;
    private volatile boolean stopped = false;      // stop() 幂等保护
    private volatile boolean forceStop = false;    // 仅 join 超时后才强制中断播放线程
    /** 连接状态是否已被弄脏（dd 卡在 raw 模式等），脏了就丢弃，绝不复用 */
    private volatile boolean dirty = false;
    private volatile boolean twoLinks = false;
    private volatile int mode = MODE_LIVE_HEX;
    private volatile int seq = 0;
    private volatile long startMs;
    private volatile long firstPlayMs = -1;
    private volatile long lastPushMs = 0;
    private volatile long lastPlayMs = 0;
    private volatile long sumPlayMs = 0;
    private volatile int playedCount = 0;

    /**
     * 建立会话。返回实际生效的编码模式。
     * 上传连接失败会抛 IOException，由调用方降级到批量链路。
     */
    public int start() throws IOException {
        startMs = System.currentTimeMillis();
        long t0 = startMs;

        up = take(0);
        long tUp = System.currentTimeMillis() - t0;
        if (up == null) throw new IOException("上传连接不可用");

        // 播放连接是「可选加速」：QNX telnetd 若不允许多连接，退回单连接串行
        try {
            pl = take(1);
            twoLinks = pl != null;
        } catch (Exception e) {
            Log.w(TAG, "播放连接不可用，改单连接串行: " + e.getMessage());
            pl = null;
            twoLinks = false;
        }
        // 第二条播放连接：无缝排程要用它轮转，让上一条 wave 还没退出时下一条就能发出去
        if (twoLinks) {
            try {
                pl2 = take(2);
                seamless = pl2 != null;
            } catch (Exception e) {
                Log.w(TAG, "第二条播放连接不可用，改逐片串行播放: " + e.getMessage());
                pl2 = null;
                seamless = false;
            }
        }
        long tAll = System.currentTimeMillis() - t0;
        Log.w(TAG, "连接就绪 上传=" + tUp + "ms 总=" + tAll + "ms"
                + (seamless ? " 无缝排程(2路播放)" : twoLinks ? " 双连接(逐片串行播放)" : " 单连接"));

        mode = (USE_FAST_ESCAPE && probeEscape()) ? MODE_LIVE_ESCAPE : MODE_LIVE_HEX;
        if (twoLinks) {
            ready = new ArrayBlockingQueue<Piece>(MAX_QUEUE + 2);
            playThread = new Thread(new Runnable() {
                @Override public void run() { playLoop(); }
            }, "cartalk-play");
            playThread.start();
        }
        Log.w(TAG, "实时会话建立 mode=" + (mode == MODE_LIVE_HEX ? "HEX" : "ESCAPE")
                + " 双连接=" + twoLinks + " chunk=" + CHUNK_MS + "ms/" + chunkBytes() + "B");
        return mode;
    }

    public int mode() { return mode; }
    public boolean twoLinks() { return twoLinks; }
    public int playedCount() { return playedCount; }
    public long firstPlayMs() { return firstPlayMs; }
    public long lastPushMs() { return lastPushMs; }

    /** 给状态栏看的实时量测摘要，改天调参全靠它 */
    public String stats() {
        return "上传" + lastPushMs + "ms · 起播"
                + (firstPlayMs < 0 ? "—" : firstPlayMs + "ms") + " · 已播" + playedCount + "片"
                + (twoLinks ? " · 双连接" : " · 单连接");
    }

    /**
     * 推送一个分片。双连接模式下只负责「上传 + 还原」，把序号交给播放线程后立即返回；
     * 单连接模式下就地播完再返回（由外层流水线自然串行）。
     */
    public void push(byte[] pcm) throws IOException {
        push(pcm, SAMPLE_RATE);
    }

    /**
     * 指定采样率推片。数据量是实时性的第一瓶颈：QNX 侧 awk 逐字符还原，
     * 16 kHz 一片 400ms 要还原 12844 字节（hex 25688 字符），8 kHz 只要一半。
     * 喊话用 8 kHz 已实车验证「很清晰」，所以留这个入口给上车后的调参。
     */
    public void push(byte[] pcm, int rate) throws IOException {
        byte[] wav = WavUtil.pcmToWav(pcm, rate);
        final int n = ++seq;
        long t0 = System.currentTimeMillis();
        try {
            uploadChunk(wav, n);
        } catch (IOException e) {
            Log.w(TAG, "push[" + n + "] 失败，重建上传连接重发: " + e.getMessage());
            dirty = true;
            up.close();
            up = new QnxClient();
            up.connect();
            up.drainInput();
            uploadChunk(wav, n);
        }
        lastPushMs = System.currentTimeMillis() - t0;
        Log.w(TAG, "push[" + n + "] 上传+还原=" + lastPushMs + "ms / 分片=" + CHUNK_MS + "ms");

        if (twoLinks) {
            // 时长按真实字节数算：首片 480ms、后续 960ms 不同，排程全靠这个数推进
            int durMs = (int) Math.round(pcm.length / (double) (rate * 2) * 1000);
            Piece pc = new Piece(n, durMs);
            while (!ready.offer(pc)) ready.poll();   // 播放追不上时丢最旧
        } else {
            playOn(up, n);
        }
    }

    /**
     * 构造「一条命令串」：切 raw → dd 精确收字节 → awk 还原 → 恢复 tty → 输出完成标记。
     * 抽成 public static 是为了离线自检能做 sh -n 语法检查（见 test/OfflineCheck.java）。
     *
     * @param ddCount dd 的 count：HEX 模式是 hex 文本长度，ESCAPE 模式是还原后的 WAV 长度
     */
    public static String buildSetup(int ddCount, String remote, int n, boolean escapeMode) {
        String stty = "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; ";
        String tail = " 2>/dev/null; stty -icanon; echo CT\"\"OK_\"\"" + n;
        if (escapeMode) {
            return stty + "dd bs=1 count=" + ddCount + " of=" + remote + tail;
        }
        // 不让 dd 做接收：dd bs=1 是「每字节一次 read」，12989 字符实测要 650ms，
        // 而 400ms 分片只给 400ms 预算，必然追不上、车外断续。
        // 改成 awk 直接从 stdin 读行（内部按块缓冲，read 次数降到几十次），
        // 收到 CTEND 行就退出。hex 只含 0-9a-f 与换行，raw 模式下逐字节透明。
        String awk = "awk '/^CTEND$/{exit} {gsub(/[^0-9a-fA-F]/,\"\"); "
                   + "for(i=1;i<=length($0);i+=2) printf \"%c\", "
                   + "strtonum(\"0x\" substr($0,i,2))}' > " + remote;
        return stty + awk + "; stty -icanon; echo CT\"\"OK_\"\"" + n;
    }

    /** 数据流结束标记：awk 见到这一行就退出，不需要精确字节数 */
    public static final String HEXEND = QnxClient.HEX_END;

    /** 播放命令：播完即删该分片，再输出完成标记。必须带 QnxClient.WAVE_ARGS 的 -f 768 */
    public static String buildPlayCommand(int n) {
        String f = DIR + "live_" + n + ".wav";
        return "/bin/wave " + QnxClient.WAVE_ARGS + " " + f + "; rm -f " + f
                + "; echo CT\"\"PLAY_\"\"" + n;
    }

    /**
     * 无缝排程用的播放命令：wave 放后台跑，命令立刻返回，方便预先下发下一条。
     * 输出全部丢弃，否则 wave 的 "Using card ..." 会混进 telnet 输入流。
     * 这里**不删文件**：wave 还在读它，删了虽然 Unix 语义上仍可读，
     * 但 NFS 上依赖 unlink 后继续读不划算，统一在收尾时清。
     */
    public static String buildPlayCommandBg(int n) {
        String f = DIR + "live_" + n + ".wav";
        return "/bin/wave " + QnxClient.WAVE_ARGS + " " + f
                + " > /dev/null 2>&1 & echo CT\"\"PLAY_\"\"" + n;
    }

    public static String okMark(int n) { return "CTOK_" + n; }
    public static String playMark(int n) { return "CTPLAY_" + n; }

    /**
     * 无缝排程的时刻计算（纯函数，抽出来是为了离线自检能验证「相邻片不重叠」）。
     *
     * 规则只有一条：**相邻两条播放命令的间隔，不小于上一片的真实音频时长**。
     *   · 本片早到 → 等到「上一片发出时刻 + 上一片时长」再发（原时间表的作用）
     *   · 本片晚到 → 立即发，绝不补发一串，也不把落后量传给下一片
     * 这样两个后台 wave 不可能同时在播，也就不会有「紧贴着叠一下」的重复。
     *
     * @param lastSentAt 上一片命令真正发出的时刻（<=0 表示首片）
     * @param lastDurMs  上一片的真实音频时长（首片/后续片不同，不能用常量）
     * @param arriveAt   本片到达播放线程的时刻
     */
    public static long nextLaunchTime(long lastSentAt, int lastDurMs, long arriveAt) {
        if (lastSentAt <= 0) return arriveAt;
        long earliest = lastSentAt + lastDurMs;
        return arriveAt < earliest ? earliest : arriveAt;
    }

    /** 一条 shell 命令串起 stty/dd/awk/完成标记，App 写完数据只等这一个标记 */
    private void uploadChunk(byte[] wav, int n) throws IOException {
        long t0 = System.currentTimeMillis();
        String remote = DIR + "live_" + n + ".wav";
        boolean esc = mode == MODE_LIVE_ESCAPE;
        byte[] payload = esc ? escape(wav) : QnxClient.toHex(wav);
        String setup = buildSetup(esc ? wav.length : payload.length, remote, n, esc);
        String mark = okMark(n);

        up.resetInput();
        up.sendLine(setup);
        long t1 = System.currentTimeMillis();
        sleep(200);                              // 等 stty raw 生效、dd 启动

        // 分块 + 微节流：tty 输入队列有限，一次性灌入会丢字节（实车验证过）
        for (int i = 0; i < payload.length; i += 2048) {
            up.writeRaw(payload, i, Math.min(2048, payload.length - i));
            sleep(3);
        }
        byte[] pad = new byte[PAD];
        Arrays.fill(pad, (byte) 0x20);
        up.writeRaw(pad, 0, pad.length);
        up.writeRaw(new byte[]{'\n'}, 0, 1);
        // awk 靠这一行收尾，不用 count 精确对字节（空格行会被 gsub 清空，不产生输出）
        if (!esc) {
            byte[] endMark = (HEXEND + "\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            up.writeRaw(endMark, 0, endMark.length);
        }
        long t2 = System.currentTimeMillis();

        if (!up.waitFor(mark, Math.max(5000, payload.length / 4))) {
            dirty = true;
            throw new IOException("分片上传/还原超时 (mark=" + mark + ")");
        }
        long t3 = System.currentTimeMillis();
        up.resetInput();
        // 分段耗时：启动(命令下发+stty) / 写入 / 等 dd+awk 完成。调参只看得懂这行就够了。
        Log.w(TAG, "push[" + n + "] 启动=" + (t1 - t0) + "ms 写=" + (t2 - t1 - 200)
                + "ms 等标记=" + (t3 - t2) + "ms 共=" + (t3 - t0) + "ms/" + payload.length + "B");
    }

    /** 播放一个已就绪的分片，等到 wave 真正退出才返回 */
    private void playOn(QnxClient c, int n) throws IOException {
        String mark = playMark(n);
        if (firstPlayMs < 0) {
            firstPlayMs = System.currentTimeMillis() - startMs;
            Log.w(TAG, "首片起播延迟=" + firstPlayMs + "ms");
        }
        long t0 = System.currentTimeMillis();
        c.resetInput();
        c.sendLine(buildPlayCommand(n));
        if (!c.waitFor(mark, CHUNK_MS + 4000))
            throw new IOException("wave 播放超时 (mark=" + mark + ")");
        lastPlayMs = System.currentTimeMillis() - t0;
        sumPlayMs += lastPlayMs;
        playedCount++;
        // 这段音频只有 CHUNK_MS 长，多出来的就是 wave 启停设备的固定开销。
        // 只要 开销 > 0，播放就永远追不上推流，队列必然丢片 → 车外断续。
        Log.w(TAG, "play[" + n + "] wave占用=" + lastPlayMs + "ms / 音频=" + CHUNK_MS
                + "ms 开销=" + (lastPlayMs - CHUNK_MS) + "ms");
        c.resetInput();
    }

    private void playLoop() {
        // 只由队尾 END 哨兵结束，不能因为 stop() 置位就提前退出：
        // 否则松手前已入队的分片会被切掉，最后半句丢失。
        while (true) {
            Piece p;
            try { p = ready.poll(200, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { break; }
            if (p == null) { if (forceStop) break; continue; }
            if (p.n < 0) break;                  // END 哨兵：前面已入队的片都发完了
            try {
                if (seamless) launch(p);
                else playOn(pl, p.n);
            } catch (Exception e) {
                Log.w(TAG, "播放[" + p.n + "] 失败: " + e.getMessage());
                try { recoverPlayLinks(); }
                catch (Exception ce) { Log.w(TAG, "播放连接重建失败，停止: " + ce.getMessage()); break; }
            }
        }
    }

    /**
     * 无缝排程：把播放命令按「上一片真实发出时刻 + 上一片音频时长」发出去，
     * 不在这里等 wave 退出。
     *
     * 为什么用「硬下限」而不是原来那样累加理想时间表：wave 每片有约 55ms 的固定
     * 启停开销，逐片串行时这段就是车外听到的空洞，所以两路连接轮流预下发。但
     * 分片会因上传抖动晚到 300~500ms，原逻辑 `wait<0` 就直接发、且把落后量
     * 原封不动累加到 nextLaunchAt —— 结果后面连续几片都按「实际到达间隔」发，
     * 实测 873ms 比音频 960ms 短 87ms，两个后台 wave 叠着播，听感就是「重复」。
     * 现在晚到就立即发、并按真实发出时刻重新锚定，落后量绝不传递。
     */
    private void launch(Piece p) throws IOException {
        long arriveAt = System.currentTimeMillis();
        long sendAt = nextLaunchTime(lastLaunchAt, lastDurMs, arriveAt);
        long wait = sendAt - System.currentTimeMillis();
        if (wait > 0) sleep(wait);

        if (firstPlayMs < 0) {
            firstPlayMs = System.currentTimeMillis() - startMs;
            Log.w(TAG, "首片起播延迟=" + firstPlayMs + "ms");
        }
        QnxClient c = ((plTurn++ & 1) == 0) ? pl : pl2;
        c.resetInput();
        c.sendLine(buildPlayCommandBg(p.n));
        long sentAt = System.currentTimeMillis();
        long gap = lastLaunchAt > 0 ? sentAt - lastLaunchAt : 0;
        int prevDur = lastDurMs;
        boolean overlap = lastLaunchAt > 0 && gap < prevDur;
        lastLaunchAt = sentAt;
        lastDurMs = p.durMs;
        /* 按真实发出时刻重新锚定，任何落后/抖动都不累积到下一片 */
        nextLaunchAt = sentAt + p.durMs;
        playedCount++;
        lastPlayMs = p.durMs;
        sumPlayMs += p.durMs;
        Log.w(TAG, "play[" + p.n + "] 排程 音频=" + p.durMs + "ms 上片间隔=" + gap
                + "ms 下限=" + prevDur + "ms" + (overlap ? " 重叠!" : "")
                + " 连接=" + ((plTurn & 1) == 0 ? "B" : "A"));
    }

    /** 播放连接出错时重建两条，时间表同步复位 */
    private void recoverPlayLinks() throws IOException {
        nextLaunchAt = 0;
        lastLaunchAt = 0;          // 连接重建后重新起算，别拿旧时刻继续等
        lastDurMs = 0;
        QnxClient a = new QnxClient();
        a.connect();
        a.drainInput();
        pl = a;
        try {
            QnxClient b = new QnxClient();
            b.connect();
            b.drainInput();
            pl2 = b;
        } catch (Exception e) {
            Log.w(TAG, "第二条播放连接重建失败，降级为逐片串行: " + e.getMessage());
            seamless = false;
        }
    }

    /**
     * 结束会话。
     *
     * 松手后要「尽快停」：把还没播的积压清掉，只留最后一片（保住结尾那半句），
     * 这样收尾最多再响 CHUNK_MS 加一点，而不是把积压全部播完拖好几秒。
     * 等待有上界，超时就中断播放线程——绝不能让页面卡在「正在收尾」。
     * 连接不关，还回池里给下一次按下复用。
     */
    public synchronized void stop() {
        if (stopped) return;                     // pipelineLoop 与 finishSession 可能各调一次
        stopped = true;
        if (playThread != null && ready != null) {
            Piece last = null, x;
            while ((x = ready.poll()) != null) if (x.n > 0) last = x;
            if (last != null) ready.offer(last);
            ready.offer(END_PIECE);
            joinQuiet(playThread, CHUNK_MS + 4500L);
            if (playThread.isAlive()) { forceStop = true; playThread.interrupt(); }
        }
        // 无缝排程是「发出去就不管」，播放线程退出时后台 wave 可能还在响。
        // 等到时间表走完（最后一片的出声时刻 + 一点余量）再清理，别把结尾切掉。
        if (seamless && lastLaunchAt > 0) {
            long wait = (lastLaunchAt + lastDurMs + 260) - System.currentTimeMillis();
            if (wait > 0 && wait < 4000) sleep(wait);
        }
        try {
            if (up != null && !dirty) {
                up.resetInput();
                up.sendLine("rm -f " + DIR + "live_*.wav " + DIR + "live.hex; echo CT\"\"IDLE");
                sleep(120);                      // 让 shell 先吃掉这条命令再复用
                if (!up.waitFor(OK_IDLE, 600)) dirty = true;
                up.resetInput();
            }
        } catch (Exception ignore) { dirty = true; }

        if (dirty) {
            if (pl != null) pl.close();
            if (pl2 != null) pl2.close();
            if (up != null) up.close();
        } else {
            giveBack(pl, 1);
            giveBack(pl2, 2);
            giveBack(up, 0);
        }
        pl = null;
        pl2 = null;
        up = null;
        Log.w(TAG, "实时会话结束 推送=" + seq + " 播放=" + playedCount
                + " 平均播放=" + (playedCount > 0 ? sumPlayMs / playedCount : 0) + "ms"
                + " 首片起播=" + firstPlayMs + "ms 末片上传=" + lastPushMs + "ms"
                + (dirty ? " 连接已丢弃" : " 连接已归池"));
    }

    /**
     * 紧凑 telnet 转义（待实车验证）。
     * 0xFF 是 IAC 必须双写；标准 NVT 里裸 CR(0x0D) 也特殊，用 CR NUL 表示一个真实 CR。
     */
    private static byte[] escape(byte[] src) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(src.length + src.length / 4 + 16);
        for (byte b : src) {
            int v = b & 0xFF;
            if (v == 0xFF) { o.write(0xFF); o.write(0xFF); }
            else if (v == 0x0D) { o.write(0x0D); o.write(0x00); }
            else o.write(v);
        }
        return o.toByteArray();
    }

    /** ESCAPE 自检：上传 0x00~0xFF 的 1024 字节探针，比对 QNX 侧 cksum */
    private boolean probeEscape() {
        QnxClient t = new QnxClient();
        try {
            t.connect();
            t.drainInput();
            byte[] probe = new byte[1024];
            for (int i = 0; i < probe.length; i++) probe[i] = (byte) i;
            byte[] enc = escape(probe);
            String path = DIR + "ct_probe.bin";
            t.beginRaw(probe.length, path);
            t.writeRaw(enc, 0, enc.length);
            t.endRaw(800);
            long actual = t.remoteCksum(path);
            long expected = QnxClient.posixCksum(probe);
            Log.w(TAG, "ESCAPE 探针 期望=" + expected + " 实际=" + actual);
            t.sendLine("rm -f " + path);
            return actual == expected;
        } catch (Exception e) {
            Log.w(TAG, "ESCAPE 探针失败，保持 HEX: " + e.getMessage());
            return false;
        } finally {
            t.close();       // 探针若让 dd 卡住，这个连接直接丢弃，不影响主链路
        }
    }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null) return;
        try { t.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
