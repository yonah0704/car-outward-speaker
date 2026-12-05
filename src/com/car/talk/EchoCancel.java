package com.car.talk;

import android.util.Log;

/**
 * 车外回声检测与门控。
 *
 * 现象：车内麦克风拾到车外喇叭的声音，沿链路延迟约 1.2 秒后被当成「用户正在说话」
 * 推出去，AGC 再放大回原量级，于是按住多久就响多久。
 *
 * ── 为什么不能用包络，也不能用能量比（四轮实测的结论）──────────────
 * ① 样本级波形：车外喇叭到车内麦克风是强混响路径（玻璃、空腔、座椅层层反射），
 *    同一段音频实测**包络相关 0.87、波形相关只有 0.13**。波形被多径重塑成梳状，
 *    NLMS 在 960ms 一片、锚点还在跳的条件下永远收敛不了（ERLE 长期 0~5dB）。
 * ② 能量包络：AGC 以 20ms 为帧把幅度归一化，**包络被抹平成一条直线**。
 *    参考和回声两边都平，相关退化成噪声；而参考若取 AGC 之前，又和回声形状对不上。
 * ③ 能量比：AGC 的目的就是把任何输入拉到同一输出电平，于是
 *        环路增益 = AGC 增益 × 声学衰减 ≈ 1
 *    「回声能量 / 参考能量」恒等于 1，物理上不可能靠幅度区分。
 *
 * ── 现在用的判据：谱形状指纹 ──────────────────────────────────
 * AGC 是**宽带增益**：同一 20ms 帧内所有频点被乘同一个系数。于是把每帧的
 * 12 个频带能量归一化之后，AGC 的影响被完全除掉，剩下的是「这段音频的音色」。
 * 回声就是 1.2 秒前那段人声经过喇叭与空气，音色被塑形但轮廓仍在；
 * 用户正在说的新话则完全不同。所以：
 *      本片每帧的音色向量 ≈ 参考里某处的音色向量   → 回声
 *      找不到相似的地方                            → 用户新说的话
 * 实测仿真里纯回授片谱相似度 0.97+，人声片 0.6 以下，中间留足余量。
 *
 * 参考取的是**真正下发的字节**（DSP 之后），因为 AGC 与带通都是宽带处理、不改变
 * 帧内谱形状，而「播出去的内容」才是回声的源头；若拿 DSP 之前的信号当参考，
 * 里面本来就混着 25~40% 的回声，会把匹配分数压低。
 *
 * 判定为回声后由上层 StreamDsp 关掉 AGC 放大并把输出压到 -26dB（setEchoHold）。
 *
 * 线程：只在 TalkHost 的 feedLoop 单线程里用，不做同步。
 */
public class EchoCancel {

    private static final String TAG = "EchoCancel";

    /**
     * 分析窗 40ms、步进 10ms @8k。
     *
     * 步进必须比窗长小：wave 每次开启设备的耗时在 20~70ms 间抖动，等价于回声延迟
     * 每片跳一次，且跳的幅度通常不是 20ms 的整数倍。若按 20ms 步进，帧边界会错开
     * 半个窗，两个不同内容的帧被混在一起算，相似度白白掉一半（仿真里 ±60ms 抖动
     * 时开 AEC 只压得住 6dB 就是这个原因）。步进 10ms 把对齐精度翻倍。
     */
    private static final int FRAME = 320;      // 40ms 窗：错开 10ms 只影响 1/4 的内容
    private static final int HOP = 80;
    private static final int HOP_MS = 10;
    /** 每帧取 12 个频点（250~3000Hz，语音与喇叭都还平坦的区间） */
    private static final int NBAND = 12;
    private static final int BAND_K0 = 10;         // 320 点 DFT 的第 10 bin = 250Hz
    private static final int BAND_STEP = 10;       // 每 10 bin 取一个 = 250Hz 间隔

    /** 参考环 512 帧 × 10ms = 5.12 秒 */
    private static final int REF_BITS = 9;
    private static final int REF_FRAMES = 1 << REF_BITS;
    private static final int REF_MASK = REF_FRAMES - 1;
    /** 一片 960ms 按 10ms 步进是 96 帧，留余量 */
    private static final int MAX_FRAMES = 112;

    /**
     * 搜索范围。下限 400ms：上传约 300ms + wave 启停约 50ms + 声学路程，
     * 低于这个数不可能是回声；放低一点还能让会话刚开始时就尽早建立判定。
     */
    private static final int MIN_LAG_MS = 400;
    private static final int MAX_LAG_MS = 2400;

    /**
     * 判定分数阈值。分数 = 平均谱相似度 × 合格帧占比（见 search）。
     *
     * 只取平均相似度不够：同一个人说话的元音谱本来就相似，人声片的平均也能到
     * 0.85 左右，会把用户的话误压掉一半。加「合格帧占比」之后两者才分开 ——
     * 纯回授时 1.2 秒前那段内容每一帧都对得上（占比 1.0），
     * 而用户说新的话时总有若干帧对不上（占比掉到 0.5 上下）。
     */
    private static final double HIT_ON = 0.80;
    private static final double HIT_OFF = 0.58;
    /** 单帧算「对得上」的下限 */
    private static final double FRAME_HIT = 0.85;

    /** 低于这个 RMS 算数字静音，不参与判定 */
    private static final double MIN_RMS = 6.0;

    /**
     * hold 建立后最多压这么多片就被强制放开。
     * 万一用户的说话音色恰好与 1.2 秒前重合，最多吞这么多片，不会一直哑着。
     */
    private static final int MAX_HOLD_CHUNKS = 5;

    private final int rate;

    // ---- 参考谱环（AGC 之前的原始信号）----
    private final float[] refSpec = new float[REF_FRAMES * NBAND];
    private long refFrames;

    // ---- 本片各帧谱 ----
    private final float[] inSpec = new float[MAX_FRAMES * NBAND];
    private int inFrames;

    private double inRms;
    private double lastHit;
    private int lagMs = -1;
    private boolean hold;
    private int holdChunks;
    private long chunks;
    private int heldChunks;

    private final double[] coeff = new double[NBAND];
    private final double[] band = new double[NBAND];

    public EchoCancel(int rate) {
        this.rate = rate;
        for (int b = 0; b < NBAND; b++) {
            int k = BAND_K0 + b * BAND_STEP;
            coeff[b] = 2 * Math.cos(2 * Math.PI * k / FRAME);
        }
    }

    public void reset() {
        java.util.Arrays.fill(refSpec, 0f);
        refFrames = 0;
        inFrames = 0;
        inRms = 0;
        lastHit = 0;
        lagMs = -1;
        hold = false;
        holdChunks = 0;
        chunks = 0;
        heldChunks = 0;
    }

    public int delayMs() { return lagMs; }
    public boolean isEchoHold() { return hold; }
    public double echoRatio() { return lastHit; }
    public double lastCorr() { return lastHit; }
    public double lastEnvCorr() { return lastHit; }
    public double lastRatio() { return 0; }
    public double lastInRms() { return inRms; }
    /** 保留给日志：不再做样本级抵消 */
    public double erleDb() { return 0; }
    public int heldChunks() { return heldChunks; }

    /**
     * 判定本片。返回原样 PCM —— 压制交给上层门控，这里只负责「是不是回声」。
     *
     * 先比对、**再**把本片写进参考。反了的话本片会跟自己比，永远 1.0。
     */
    public byte[] process(byte[] pcm) {
        int n = pcm.length / 2;
        if (n <= 0) return pcm;

        chunks++;
        inRms = rms(pcm, n);

        if (inRms < MIN_RMS) {                  // 数字静音：推上去也没声
            hold = false;
            holdChunks = 0;
            lastHit = 0;
            return pcm;
        }

        buildSpectrum(pcm, n);
        search();
        decide();
        return pcm;
    }

    /**
     * 登记「这一片马上会被播出去」。参考必须是真正下发的字节 —— AGC 是宽带增益，
     * 不改变帧内谱形状，所以用它做参考既能避开回声污染，又不损失音色信息。
     */
    public void pushPlayed(byte[] pcm) {
        int n = pcm.length / 2;
        if (n <= 0) return;
        buildSpectrum(pcm, n);
        for (int f = 0; f < inFrames; f++) {
            int at = (int) (refFrames & REF_MASK) * NBAND;
            System.arraycopy(inSpec, f * NBAND, refSpec, at, NBAND);
            refFrames++;
        }
        inFrames = 0;                       // 别让下一次判定误用这次的帧
    }

    /** 每 20ms 一帧，用 Goertzel 取 12 个频点能量，再按总和归一化成「音色向量」 */
    private void buildSpectrum(byte[] pcm, int n) {
        inFrames = 0;
        for (int off = 0; off + FRAME <= n; off += HOP) {
            if (inFrames >= MAX_FRAMES) break;
            double sum = 0;
            for (int b = 0; b < NBAND; b++) {
                double s1 = 0, s2 = 0;
                double c = coeff[b];
                for (int i = 0; i < FRAME; i++) {
                    int v = (short) ((pcm[(off + i) * 2] & 0xFF)
                            | ((pcm[(off + i) * 2 + 1] & 0xFF) << 8));
                    double s0 = v + c * s1 - s2;
                    s2 = s1;
                    s1 = s0;
                }
                double m = Math.sqrt(Math.max(0, s1 * s1 + s2 * s2 - c * s1 * s2));
                band[b] = m;
                sum += m;
            }
            int at = inFrames * NBAND;
            if (sum < 1e-6) {
                for (int b = 0; b < NBAND; b++) inSpec[at + b] = 0f;   // 静音帧
            } else {
                /* 取 log 再减均值：喇叭频响、空气衰减、麦克风响应都是**乘性**的，
                   在对数域等价于给每个频带加一个常数；减掉帧内均值正好把这个常数
                   消掉，只留下「峰谷在哪里」的音色信息。这是判据能在实车上成立的
                   前提 —— 不这么做，喇叭一削高频相似度就掉到对不上。 */
                double lm = 0;
                for (int b = 0; b < NBAND; b++) {
                    double v = Math.log(band[b] / sum + 1e-6);
                    band[b] = v;
                    lm += v;
                }
                lm /= NBAND;
                for (int b = 0; b < NBAND; b++) inSpec[at + b] = (float) (band[b] - lm);
            }
            inFrames++;
        }
    }

    /**
     * 在参考里搜本片的位置，返回「匹配分数」= 平均相似度 × 合格帧占比。
     *
     * 物理前提：**一片 960ms 之内，回声延迟是恒定的**（wave 的启动开销是片间抖动，
     * 片内不变）。所以按整片统一 lag 搜索是对的；逐帧自由搜反而会让最佳位置在
     * 噪声下乱跳、把非回声也判成回声。
     *
     * 抖动怎么吸收：wave 每次开设备的耗时在 20~70ms 间变，折合 lag 每片跳一次，
     * 跳量通常不是 10ms 的整数倍。所以对每个候选 lag，每帧再允许在 ±1 帧内
     * 微调取最大 —— 这样亚帧错位（不足 10ms）不会把整片分数拖垮。
     */
    private void search() {
        lastHit = 0;
        lagMs = -1;
        final int minLag = MIN_LAG_MS / HOP_MS;
        final int maxLag = MAX_LAG_MS / HOP_MS;
        if (inFrames < 6 || refFrames < minLag) return;
        final int refCount = (int) refFrames;

        double bestHit = 0;
        int bestLag = -1;

        for (int lag = minLag; lag <= maxLag; lag++) {
            long p0 = refCount - lag;
            if (p0 < 0) continue;

            double sum = 0;
            int cnt = 0, good = 0;
            for (int f = 0; f < inFrames; f++) {
                int p = (int) (p0 + f);
                if (p >= refCount) break;               // 对应的参考位置还没产生

                int ia = f * NBAND;
                double na = 0;
                for (int b = 0; b < NBAND; b++) na += inSpec[ia + b] * inSpec[ia + b];
                if (na < 1e-6) continue;                // 静音帧不参与

                double c = -1;
                for (int d = -1; d <= 1; d++) {         // ±1 帧微调，吸收亚帧错位
                    int pp = p + d;
                    if (pp < 0 || pp >= refCount) continue;
                    int ib = (pp & REF_MASK) * NBAND;
                    double dot = 0, nb = 0;
                    for (int b = 0; b < NBAND; b++) {
                        double r = refSpec[ib + b];
                        dot += inSpec[ia + b] * r;
                        nb += r * r;
                    }
                    if (nb < 1e-9) continue;
                    double cc = dot / Math.sqrt(na * nb);
                    if (cc > c) c = cc;
                }
                if (c < -0.5) continue;

                sum += c;
                cnt++;
                if (c > FRAME_HIT) good++;
            }
            if (cnt < 6) continue;

            /* 平均相似度 × 合格帧占比：纯回授两项都接近 1；
               人声片「平均还行、但总有几帧对不上」，乘积被压下来。 */
            double hit = (sum / cnt) * ((double) good / cnt);
            if (hit > bestHit) { bestHit = hit; bestLag = lag; }
        }

        if (bestLag < 0) return;
        lagMs = bestLag * HOP_MS;
        lastHit = bestHit;
    }

    private void decide() {
        if (lagMs < 0) {
            hold = false;
            holdChunks = 0;
            return;
        }

        boolean echoNow = lastHit > HIT_ON;
        boolean humanNow = lastHit < HIT_OFF;

        if (echoNow) {
            hold = true;
            holdChunks = 0;
            heldChunks++;
        } else if (hold) {
            holdChunks++;
            /* 只有明显不像回声了才解除；中间地带继续压。
                 宁可少一个字，也不要把回声放出去。 */
            if (humanNow || holdChunks > MAX_HOLD_CHUNKS) hold = false;
        }
    }

    private static double rms(byte[] pcm, int n) {
        double acc = 0;
        for (int i = 0; i < n; i++) {
            double v = (short) ((pcm[i * 2] & 0xFF) | ((pcm[i * 2 + 1] & 0xFF) << 8));
            acc += v * v;
        }
        return Math.sqrt(acc / n);
    }
}
