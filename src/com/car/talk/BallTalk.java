package com.car.talk;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 悬浮球长按喊话的音频通道。
 *
 * 为什么不复用页面那条路：悬浮球活在 Service 里，按下时 App 通常正在后台
 * （桌面或别的应用在前台）。WebView 页面在后台时 JS 会被挂起、getUserMedia
 * 拿不到数据，所以必须在原生侧自己开 AudioRecord。这里直接从 AudioRecord
 * 采集 → 分片 → StreamDsp → LiveTalk 推流，与页面路径共用同一套 DSP 与
 * 推流实现，音色、门控、环路抑制完全一致。
 *
 * 采集用 16 kHz（车机麦克风在 16 k 更稳），推给车外前降采样到 8 kHz
 * —— 与页面路径同一个常量与同一个降采样函数，避免两条路音色不一致。
 */
final class BallTalk {

    private static final String TAG = "BallTalk";

    /** 采集率：与页面一致（PAGE_RATE），保证两条入口的音色同源 */
    private static final int REC_RATE = TalkHost.PAGE_RATE;
    /** 推给车外的采样率 */
    private static final int OUT_RATE = LiveTalk.SAMPLE_RATE;

    /** 首两片 480 ms，之后 960 ms：跟页面分片策略一致，先出声再拉长 */
    private static final int FIRST_MS = 480;
    private static final int STD_MS = LiveTalk.CHUNK_MS;

    /** 当前正在进行的会话（同一时刻只允许一条） */
    static volatile BallTalk CURRENT;

    /** 调试：从第 N 片开始连续注入 2 片激发音（模拟「说两秒」），-1 = 关闭 */
    static volatile int TEST_EXCITE_PIECE = -1;

    /** 状态回调：UI 线程。talking=true 表示已经真的开始推流 */
    interface Listener {
        void onTalkState(boolean talking, String msg);
    }

    private static final byte[] END = new byte[0];

    /** 一次喊话的硬超时（60s）。无论 UI 层出什么事（松手事件丢失、状态标志
        被旧会话回调污染、Service 被系统回收），都不允许麦克风无限开着。 */
    private static final long MAX_TALK_MS = 60000;

    private final Context app;
    private volatile Listener listener;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(LiveTalk.MAX_QUEUE);

    private volatile boolean stopFlag;
    private volatile boolean started;
    private volatile long downMs;
    private volatile StreamDsp dsp;
    private volatile LiveTalk live;
    private volatile LocalSpeaker local;
    private volatile int mode;          // 0=连接中 1/2=实时 3=不可用

    /* ---------- 无 ADB 模式的自动收尾（2026-12-08） ----------
       其它车机重启后 USB 调试是关的，LocalAdb 连不上 → 拿不到 InputService
       的 action=3（松开），喊话只能靠 60 秒硬超时。这里用「说完停顿」兜底：
       连续 silenceStopMs 毫秒没有超过阈值的电平就自己收尾。
       松手监视在线时**不启用**（那时松开事件会即时到达，静音判决只会误杀
       说话中途的停顿）。 */
    private volatile int silenceStopMs;
    private long lastLoudAt;
    private int noiseMin = Integer.MAX_VALUE;
    private volatile boolean autoStopped;

    private Thread recThread, startThread, pipeThread;

    private BallTalk(Context c, Listener l) {
        this.app = c.getApplicationContext();
        this.listener = l;
    }

    /** 从Receiver等外部收尾当前会话（没有实例引用时用） */
    static void endCurrent() {
        BallTalk t = CURRENT;
        if (t != null) t.end();
    }

    /** 是否真在喊话中。松手收尾是异步的（队列推完约几百毫秒），期间 CURRENT
     *  还没清空但 stopFlag 已置位——外部判断「再按一次=结束还是新开」必须看
     *  这个，看 CURRENT != null 会把收尾中的旧会话误判成正在喊话。 */
    static boolean isLive() {
        BallTalk t = CURRENT;
        return t != null && !t.stopFlag;
    }

    /** 检查前置条件并开一条会话；失败会把原因交给 listener，不假装成功 */
    static synchronized BallTalk begin(Context c, Listener l) {
        return begin(c, l, 0);
    }

    /**
     * @param silenceAutoMs 无 ADB 模式下的自动收尾静音阈值（毫秒，0=关闭）。
     *        只在松手监视离线时生效——在线时松手事件即时而准，不需要猜。
     */
    static synchronized BallTalk begin(Context c, Listener l, int silenceAutoMs) {
        BallTalk old = CURRENT;
        /* 上一轮如果已经在收尾（松手后还要把队列推完，约几百毫秒），
           再按住必须开新的会话，否则新声音会被旧会话的 stopFlag 直接吃掉 */
        if (old != null && !old.stopFlag) {
            /* 复用正在跑的会话时，让这一次的回调接管状态（旧 listener 会被
               FloatBallService 的代次校验挡掉，不更新它就会永远显示喊话中）。 */
            old.listener = l;
            old.silenceStopMs = silenceAutoMs;
            return old;
        }

        SharedPreferences sp = c.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        if (!sp.getBoolean("enabled", true)) {
            l.onTalkState(false, "喊话音效已关闭");
            return null;
        }
        /* R 档循环播放期间锁定通道：不允许 PTT 抢占（悬浮球/方向盘/页面都走这里或原生守卫）。 */
        TalkHost cur = TalkHost.CURRENT;
        if (cur != null && cur.isRLoopRunning()) {
            l.onTalkState(false, "R 档循环音效播放中，退出 R 档后再按住说话");
            return null;
        }
        if (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            l.onTalkState(false, "缺少麦克风权限");
            return null;
        }
        /* 只有用户真的按住 PTT 才起松手监视：进主界面/切开关都不碰系统连接。
           2026-12-08 起优先 Binder 直连（HardKeyService 推 action=3），不依赖
           ADB；Binder 不可用时才回退老的 adb logcat 流。 */
        HardKeyBinderMonitor.start(c.getApplicationContext());
        BallTalk t = new BallTalk(c, l);
        CURRENT = t;
        t.silenceStopMs = silenceAutoMs;
        t.downMs = System.currentTimeMillis();
        t.lastLoudAt = t.downMs;
        t.go();
        return t;
    }

    private void go() {
        dsp = new StreamDsp(OUT_RATE);
        /* 录音不等连接：连接要 1~2 秒，等它就会丢掉开口第一句（与 MainActivity 同理） */
        recThread = new Thread(new Runnable() {
            @Override public void run() { recordLoop(); }
        }, "ball-rec");
        recThread.start();

        startThread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (TalkHost.isSandbox()) {
                        local = new LocalSpeaker(OUT_RATE);
                        started = true;
                        listener.onTalkState(true, "车内演练中");
                    } else {
                        LiveTalk s = new LiveTalk();
                        mode = s.start();
                        /* 连接期间用户可能已经松手：不要再开播，直接收掉 */
                        if (stopFlag) { s.stop(); return; }
                        live = s;
                        started = true;
                        listener.onTalkState(true, "车外正在响");
                    }
                    pipeThread = new Thread(new Runnable() {
                        @Override public void run() { pipeLoop(); }
                    }, "ball-pipe");
                    pipeThread.start();
                } catch (Exception e) {
                    Log.w(TAG, "实时通道不可用: " + e.getMessage());
                    mode = 3;
                    LiveTalk s = live;
                    if (s != null) s.stop();
                    listener.onTalkState(false, "通道未就绪");
                }
            }
        }, "ball-start");
        startThread.start();

        /* 硬超时兜底：每秒检查一次，到点还没收到 stopFlag 就自己收尾。
           end() 内部另起线程做队列排空，这里不会 join 自己、不会死锁。 */
        new Thread(new Runnable() {
            @Override public void run() {
                long deadline = System.currentTimeMillis() + MAX_TALK_MS;
                while (!stopFlag && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                }
                if (!stopFlag) {
                    Log.w(TAG, "按住超过 " + (MAX_TALK_MS / 1000)
                            + "s，自动收尾（防止松手事件丢失导致麦克风一直开着）");
                    end();
                }
            }
        }, "ball-timeout").start();
    }

    private void recordLoop() {
        AudioRecord rec = null;
        try {
            int bufSize = AudioRecord.getMinBufferSize(REC_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (bufSize <= 0) bufSize = 1280;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, REC_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 4);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord 初始化失败");
                if (CURRENT == BallTalk.this) CURRENT = null;
                listener.onTalkState(false, "麦克风被占用");
                return;
            }
            rec.startRecording();
            byte[] buf = new byte[Math.max(1280, bufSize)];
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            int pieces = 0;

            while (!stopFlag) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                acc.write(buf, 0, n);

                int needMs = (pieces < 2) ? FIRST_MS : STD_MS;
                int need = REC_RATE * needMs / 1000 * 2;
                while (acc.size() >= need) {
                    byte[] all = acc.toByteArray();
                    byte[] chunk = Arrays.copyOf(all, need);
                    acc.reset();
                    if (all.length > need) acc.write(all, need, all.length - need);
                    pieces++;
                    emit(chunk);
                }
            }
            try { rec.stop(); } catch (Exception ignore) { }

            /* 尾片补静音成完整片：不补的话最后半句会被丢掉 */
            if (acc.size() > 2) {
                int needMs = (pieces < 2) ? FIRST_MS : STD_MS;
                int need = REC_RATE * needMs / 1000 * 2;
                byte[] tail = Arrays.copyOf(acc.toByteArray(), need);
                emit(tail);
            }
        } catch (Exception e) {
            Log.w(TAG, "录音异常 " + e);
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Exception ignore) { }
                rec.release();
            }
        }
    }

    /** 降采样 → DSP → 入队（队列满丢最旧，保实时不越拖越久） */
    private void emit(byte[] pcm16k) {
        byte[] raw = TalkHost.resample(pcm16k, REC_RATE, OUT_RATE);
        int n = ++emitted;

        /* 测试注入必须放在 DSP **之前**：它要模拟「麦克风真的听到了声音」，
           这样 AGC 和门控才看得见，也才能形成完整环路（播出→车外→回来）。 */
        int exciteFrom = TEST_EXCITE_PIECE;
        if (exciteFrom > 0 && n >= exciteFrom && n <= exciteFrom + 1) injectExcite(raw, OUT_RATE);

        /* 静音判决看「进麦克风的原始电平」（DSP 之后有门控/增益，不适合当判据） */
        int pRaw = peak(raw);
        long nowTs = System.currentTimeMillis();
        /* 底噪取历史最小值：开口即说也不会把阈值抬到听不见 */
        if (pRaw < noiseMin) noiseMin = pRaw;
        int thr = Math.max(600, Math.min(4000, noiseMin * 2));
        if (pRaw > thr) lastLoudAt = nowTs;

        StreamDsp d = dsp;
        byte[] out = (d == null) ? raw : d.process(raw);
        // 与页面实时喊话、预设音效共用同一个音量档位（详见 WavUtil.applyOutputVolume）
        out = WavUtil.applyOutputVolume(out);

        /* 逐片电平：采集是「进麦克风多少」，输出是「送去车外多少」。
           回声/啸叫在这两列上会表现为持续上升，门受压则表现为门值掉到 0.1 附近。 */
        Log.w(TAG, "片" + n + " 采集=" + TalkHost.dbfs(pRaw) + " 输出=" + TalkHost.dbfs(peak(out))
                + (d == null ? "" : " 门=" + String.format(java.util.Locale.US, "%.2f", d.gate())));

        while (!queue.offer(out)) queue.poll();

        /* 无 ADB 模式兜底：说完了停顿够久就自己收尾。任一松手监视在线时不猜——
           Binder 直连 / ADB 流的 action=3 会即时到达，静音判决反而会切断说话停顿。
           2026-12-08：必须两条都判断，只看 ADB 会在 Binder 在线时误启用静音收尾。 */
        boolean keyUpOnline = HardKeyBinderMonitor.isReady() || VrKeyUpMonitor.isOnline();
        if (silenceStopMs > 0 && !keyUpOnline
                && nowTs - lastLoudAt > silenceStopMs
                && nowTs - downMs > 1200 && !stopFlag) {
            Log.w(TAG, "静音 " + (nowTs - lastLoudAt) + "ms（阈值 " + thr + "）→ 自动收尾"
                    + "（两条松手监视都不可用：拿不到松开事件）");
            autoStopped = true;
            end();
        }
    }

    private int emitted;

    private static int peak(byte[] pcm) {
        int p = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            if (v < 0) v = -v;
            if (v > p) p = v;
        }
        return p;
    }

    /** 400ms 多频点（300/400/500/700/1000 Hz），与页面路径的 loop 测试同源 */
    private static void injectExcite(byte[] pcm, int rate) {
        double[] fs = {300, 400, 500, 700, 1000};
        int samples = Math.min(pcm.length / 2, rate * 400 / 1000);
        for (int i = 0; i < samples; i++) {
            double s = 0;
            for (double f : fs) s += Math.sin(2 * Math.PI * f * i / rate);
            short v = (short) Math.round(6000 * s / fs.length);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        Log.w(TAG, "已注入激发音（400ms 多频点）");
    }

    private void pipeLoop() {
        final LiveTalk s = live;
        final LocalSpeaker spk = local;
        while (true) {
            byte[] c;
            try { c = queue.take(); }
            catch (InterruptedException e) { break; }
            if (c.length == 0) break;
            try {
                if (s != null) s.push(c, OUT_RATE);
                else if (spk != null) spk.write(c);
                else break;
            } catch (Exception e) { Log.w(TAG, "推流中断: " + e.getMessage()); break; }
        }
    }

    /** 松手：不再收新片，但已入队的推完再停（保住最后半句） */
    void end() {
        if (stopFlag) return;
        stopFlag = true;

        new Thread(new Runnable() {
            @Override public void run() {
                joinQuiet(recThread, 3000);
                joinQuiet(startThread, 6000);
                while (!queue.offer(END)) queue.poll();
                joinQuiet(pipeThread, 20000);
                LiveTalk s = live;
                if (s != null) s.stop();
                LocalSpeaker spk = local;
                local = null;
                if (spk != null) spk.stop();

                double sec = (System.currentTimeMillis() - downMs) / 1000.0;
                String tail;
                if (s == null && spk == null) tail = "通道未就绪";
                else if (spk != null) tail = "车内演练";
                else tail = "已播" + s.playedCount() + "片 · 首片起播" + s.firstPlayMs() + "ms";
                Log.w(TAG, "喊话结束 按住=" + String.format("%.1f", sec) + "s · " + tail
                        + (autoStopped ? " · 静音自动收尾" : ""));
                TalkHost.markLastPtt(System.currentTimeMillis() - downMs);
                /* 只清自己：收尾期间用户可能已经开了新会话，不能把新的顶掉 */
                if (CURRENT == BallTalk.this) CURRENT = null;
                listener.onTalkState(false, "已结束");
            }
        }, "ball-finish").start();
    }

    boolean isStarted() { return started; }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null) return;
        try { t.join(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
