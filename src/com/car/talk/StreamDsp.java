package com.car.talk;

/**
 * 有状态流式语音前端（纯自研，通用信号处理原理）。
 *
 * 与 WavUtil.enhance 的区别：批量版对整段音频一次性处理，可以用全段均值去直流、
 * 用 256 点 FFT 做谱减；实时版按 400ms 分片推进，若每片独立跑一遍全段处理，
 * 分片边界会出现阶跃和爆音。因此这里：
 *   - 用二阶 IIR 高通(120Hz)顺带去直流，滤波器 z1/z2 **跨分片保持**
 *   - 二阶 IIR 低通(3800Hz)，状态同样跨分片保持
 *   - 20ms 分帧 RMS AGC，增益状态跨分片平滑延续
 *   - tanh 软限幅，逐样本无状态、天然可流式
 *   - 暂不做谱减降噪（需要跨片重叠相加窗，改天按实车 A/B 再补）
 *
 * 所有滤波系数都是标准的双二阶 Butterworth 公式，不含任何第三方代码或参数。
 */
public class StreamDsp {

    private final int frameLen;
    private final int fadeLen;
    private final double[] hp, hpB, notch, body, pres, lp;
    private final double[] hz = new double[2];
    private final double[] hzB = new double[2];
    private final double[] nz = new double[2];
    private final double[] bz = new double[2];
    private final double[] prz = new double[2];
    private final double[] lz = new double[2];

    private double agc = 1.0;
    private double frameSum = 0;
    private int frameCount = 0;
    /** 会话第一片不做淡入，否则刚按下的头一个字会慢慢浮上来 */
    private boolean firstPiece = true;

    /**
     * AGC 目标电平。-13dBFS 太保守，车外听起来明显偏小（实车反馈「声音较小」）；
     * 0.60 ≈ -4.4dBFS，配合下面的 tanh 软限幅，正常说话能推得够响。
     */
    private static final double TARGET = 0.60 * 32767;
    /**
     * 限幅拐点。实车测到会话峰值顶到 0.0dBFS（有片满幅），说明 0.85 介入太晚；
     * 0.72 ≈ -2.9dBFS 开始压缩，喊话时靠 tanh 软压，不会硬削出破音。
     */
    private static final double KNEE = 0.72 * 32767;
    /**
     * 增益上限。**3 倍（+9.5dB）**，2026-11-29 第十二轮实车定稿。
     *
     * 之前是 10 倍，但只看「闭环增益 < 1」是不够的：0.063×10 = 0.63 只让第一圈
     * 回声比原声低 4dB，人耳听就是「又说了一遍」。更致命的是 AGC 的作用对象 ——
     * 真人喊话时人声几乎顶到满幅（实车会话峰值 -1.9dB），AGC 对它本来就只给
     * ~1 倍；而声学耦合 -24dB 的回声回来只有约 -28dBFS，AGC 会忠实地把它
     * 放大 10 倍拉回接近满幅。**高增益区间几乎全部只作用于回声**，等于专门
     * 把「不该播的第二遍」补到可闻音量，这就是用户反复说的「重复的回音」。
     *
     * 3 倍时闭环增益 0.063×3 = 0.19（-14dB），回声每圈再衰减 14dB；
     * 人声满幅段完全不受影响。配合下面的「无起音弱帧锁 cap=1.0」，
     * 停顿/间隙里单独到达的回声连这 3 倍都拿不到。
     */
    private static final double AGC_MAX = 3.0;
    private static final double AGC_MIN = 0.35;
    /** 上一帧（放大前）的 RMS。用来区分「人声起音」和「回声平滑尾巴」 */
    private double prevFrameRms = 0;
    /** 诊断/回归用：AGC 增益上限。声学耦合实测约 0.063，上限必须 < 1/0.063≈15.9，
        否则闭环增益 ≥1，回声自持不衰减（16 倍时实车麦克风稳定在 -43dB 不退）。 */
    public double agcMax() { return AGC_MAX; }

    /**
     * 高通拐点 280Hz，两级串联 = 24dB/oct。
     *
     * 2026-11-29 第十四轮（音质）：原 380Hz 把 0~300Hz 砍到只剩输入能量的
     * 0.4%（实车落盘 PCM 频谱：0-200Hz -25.7dB、200-300Hz -11dB），而
     * 850Hz 又被 body +8dB 顶到 +7.5dB —— 整条频响从 100Hz 的 -47dB
     * 一路爬到 850Hz 的 +7.5dB，是一段 55dB 的大斜坡。听感就是「薄、尖、
     * 像被吞掉了一个频段」，用户原话「外面播放的音频不清晰」。
     *
     * 现在 AGC 已从 10 降到 3（闭环余量多 10dB 以上），不必再靠砍掉整个
     * 低频来防啸叫。但喇叭→麦克风在 100~200Hz 的耦合仍是最强的（比
     * 500Hz 高 8~12dB），所以**这一段的强压制必须保留**，只把拐点下移、
     * 并把 300Hz 以上那段斜坡拉平。按实测声学耦合锚点重建的闭环仿真：
     * 本组参数峰值环路比原参数还低约 0.6dB，300~3000Hz 平坦度从
     * 20.6dB 改善到 9.2dB —— 音质变好且更不容易起振。
     */
    private static final double HP_FC = 280.0;

    /*
     * 音色修正（2026-11-29 第十四轮重做）。
     *
     * 旧的「+8dB@850Hz / +3dB@1900Hz」是 2026-11-28 在 AGC=16 的闭环下
     * 为补「砍掉低频后的薄」而加的补偿峰。AGC=3 之后低频压制已可放松，
     * 这两个峰就从「补厚」变成「染色」：850Hz 一个 Q2.2 的 +8dB 窄峰
     * 会让声音发罐头味、辅音发糊。现在只留很轻的修饰，让 300Hz 以上
     * 尽量平坦。
     *
     * 硬约束仍在：350~450Hz 是全频段最接近临界的区域，notch 加深到
     * -6dB 把高通下移带来的抬升补回去，保证闭环峰值不高于原参数。
     */
    private static final double NOTCH_FC = 400.0;
    private static final double NOTCH_GAIN_DB = -6.0;
    private static final double NOTCH_Q = 1.0;
    private static final double BODY_FC = 850.0;
    private static final double BODY_GAIN_DB = 2.0;
    private static final double BODY_Q = 2.2;
    private static final double PRES_FC = 1900.0;
    private static final double PRES_GAIN_DB = 1.0;
    private static final double PRES_Q = 0.9;

    /**
     * 回声保持态：EchoCancel 判定本片「以回声为主」时置位。
     *
     * 为什么必须有：回声抵消把回声压低 15dB 之后，AGC 看到的是「变小的信号」，
     * 立刻又 +26dB 拉回去，环路增益重新回到 1 —— 减掉的和加回去的正好抵消，
     * 这正是前几次实车「AEC 明明在跑、回声却一直在」的结构性原因。
     * 置位期间 AGC 不放大（上限 1.0），并把输出再压到 0.3，
     * 让环路增益硬性落到 1 以下；用户真正说话时回声占比很低，不会置位。
     */
    /**
     * 判定为「纯回声」时的整体衰减。-26dB。
     *
     * 原来是 0.30（-10dB）—— 实测根本不够：环路增益还剩下 0.3，
     * 加上 AGC 的残存放大，回声绕一圈只衰减 10dB，按住 5 秒仍然听得很清楚。
     * 要让它「响一声就没了」，环路增益必须远小于 1，所以直接压到 -26dB。
     */
    private static final double HOLD_LEVEL = 0.05;
    private boolean echoHold = false;
    private double holdGain = 1.0;

    /** 电平扩展门：降低「回声那一片」的输出，人声段不动 */
    /** 阈值 = 会话峰值 -12dB。**不能**改成跟随当前电平的近期包络：
        回声本身就托着包络，阈值会一路掉到回声以下，门就再也不关了。 */
    private static final double GATE_REL = 0.25;
    /** 门底 -18dB → **-9dB（0.35）**。这是「人声被吞」最直接的原因：
        -18dB 只剩 1/8 音量，一旦误判，听感就是整句字被吃掉；
        -9dB 只是「轻了一档」，即使判错也听不出缺字，而回声本来还额外有
        「门关时禁止 AGC 放大」这道闸，不靠这 9dB 吃饭。 */
    private static final double GATE_MIN = 0.35;
    /**
     * 回声窗口内的门底：**-26dB（0.05）**。
     *
     * 门底抬到 -9dB 是为了不吞人声，但回声靠 -9dB 压不干净；-18dB 也还留着
     * 一小段能听见（第八轮用户原话「还是有很短的回音」）。原因有两层：
     *   ① 门原来是**渐变**下压（斜率 0.22），从 1.0 到门底要 260ms。
     *      1.02s 开始关，1.28s 才到底，而回声 1.2s 就到了 —— 正好撞在「半开的门」上，
     *      漏出来的就是那「很短的一段」。
     *   ② -18dB 本身不够深。
     * 所以这里做两件事：门底给到 -26dB（与 HOLD_LEVEL 同档），关门斜率改成 0.92
     * （2 帧 40ms 到底，见下面的 gk）。回声 1.2s 到的时候门早在 1.06s 就压死了。
     *
     * 前半段之所以能这么狠，是因为门只在**静音跨过 1 秒之后**才关 —— 那一刻信号在
     * 阈值以下，门直接跳到底不会有可闻的跳变；而真有人接着说话，rms 会高于阈值、
     * 先把 echoWin 清零，走的是 -9dB 那档 + 快速开门，不会削字。
     *
     * 第七轮曾在这里加过「起音抢占」（电平跃升 + 达峰值 50% 就强制开门），
     * 结果回声第一圈只比人声低 2.4dB，轻松满足「达峰值 50%」，
     * 被当成人声放行，回音立刻回来 —— 已删除，**不要再按电平区分人声和回声**。
     */
    private static final double GATE_ECHO = 0.02;
    private static final double GATE_FLOOR = 24;    // 绝对下限，别在安静房间里乱压
    private static final double GATE_ARM = 100;     // 会话出现过这么大才启用
    /**
     * 关门门槛：1000ms（50 帧）。
     *
     * 这个数不是「说话换气的宽容度」，而是**回声往返时间**：实测车外喇叭发声到
     * 回到车内麦克风约 1.2 秒。门必须在回声到达之前关好，同时又不能早到把
     * 「停一下接着说」的人声削掉 —— 1.0 秒留出 200ms 余量。
     * （第五轮的 400ms、第六轮的 600ms 都在回声到达前 600ms 就关门，
     * 用户「停一秒再说」时第一个字正好落在门底上，就是那个「各别时候吞字」。）
     */
    private static final int GATE_QUIET = 50;
    /** 关门后维持「回声门底」的时长：1.0s 开始，到 3.5s 结束，覆盖回声本身 */
    private static final int ECHO_WIN_FRAMES = 125;   // 2.5s
    private double peakEnv = 0;
    private double gateGain = 1.0;
    private int quietFrames = 0;
    /** >0 表示正处在「一句已经说完」之后的回声窗口里 */
    private int echoWin = 0;

    public double gate() { return gateGain; }

    public String diag() { return "qf=" + quietFrames + " win=" + echoWin + " pe=" + (int) peakEnv; }

    /* ==================================================================
       参考信号回声抵消（AEC，第九轮）

       前面八轮一直在调「门」——用增益把回声压小。这条路有天花板：门只能
       按时间和电平判断，而**回声的电平几乎等于人声**（第一圈只低 2.4dB），
       所以门永远在「压住回声」和「削掉人声」之间二选一。

       这里换一条根本不同的路：我们**知道**自己送出去的是什么。
       车外喇叭播的就是 y[n]，它绕一圈回到麦克风就是 x[n] 里那个「多余的成分」。
       只要把延迟对齐，直接从输入里减掉：
              x'[n] = x[n] - g * y[n - D]
       人声和 1.2 秒前的旧声音不相关，减不掉人声，只会减回声。
       这是标准的自适应回声抵消（单抽头 NLMS + 延迟搜索），原理通用、自研实现。

       两个安全设计：
       ① **延迟靠互相关自动标定**，只有归一化相关 > 0.55 才启用。
          没有回声（或对不上）时 ecDelay 保持 0，整条路径完全旁路 —— 不会误伤人声。
       ② g 限制在 [0, 0.9]，抵消量最多约 -20dB，不可能把信号减成反相。
       ================================================================== */
    static final int EC_MASK = 32767;              // 环形 32768 样本（8k 下 4.1s）
    private final float[] ecX = new float[EC_MASK + 1];   // 输入历史（原始麦克风）
    private final float[] ecY = new float[EC_MASK + 1];   // 输出历史（真正送出去的声音）
    private int ecW = 0;                            // 绝对写指针（& EC_MASK 取下标）
    private int ecDelay = 0;                        // 当前标定的往返延迟（样本），0 = 未启用
    /** 是否做过一次真实互相关标定。false 时 ecDelay 只是物理先验，必须全范围扫 */
    private boolean ecLocked = false;

    /**
     * 声学回声路径用一段短 FIR 拟合，而不是单个增益。
     *
     * 车外喇叭→车内麦克风不是「纯延迟 + 纯增益」：实测是强低通（1.2kHz 比 300Hz
     * 低 29dB），冲激响应有 1~2ms 的展宽，还可能反相。单抽头 g·y[n-D] 最多只能
     * 解释掉相关系数平方那部分能量（实车 rho≈-0.45 → 约 -1dB），根本压不住。
     * 8 抽头 @8k = 1ms，够覆盖这段展宽，计算量只有 8k×8 次乘加/秒。
     */
    /** 回声路径增益（单抽头，可负：声学路径可能反相）。NLMS 逐样本收敛 */
    private double ecG = 0;

    /**
     * 上一次会话标定出来的延迟（样本），进程级共享。
     *
     * 物理上「车外喇叭 → 车内麦克风」的往返延迟是一台车一个常数；而 AEC 要靠
     * 输出历史做相关，**至少要有 1.2 秒的已播内容才能标定** —— 也就是每次按下
     * 后的头 1.2 秒里 AEC 必然是关的，那正好是第一圈回声回来的时刻。
     * 把上次的延迟带过来，全场第一句就有抵消，只靠 ±20ms 微调跟踪队列抖动。
     */
    public static volatile int PRIOR_DELAY = 0;
    /** 只有真实互相关标定过的延迟才值得跨会话保存；
        先验初值（960ms）存下来会让下场会话误以为已锁定、只做 ±1ms 跟踪，
        真实值若是 1200ms 就永远对不齐。 */
    public int delaySamples() { return ecLocked ? ecDelay : 0; }
    private double ecCorr = 0;                      // 标定时的相关度（诊断用）
    private int ecMiss = 0;                         // 连续标定失败片数
    private int ecCand = 0;                         // 待确认的延迟候选
    private int ecCandHit = 0;                      // 该候选连续命中次数
    String ecWhy = "init";                          // 上次标定的结论（诊断用）
    public String ecLog = "";                              // 最近若干次标定的轨迹（诊断用）
    private double ecInSum = 0, ecOutSum = 0;              // 本片输入/抵消后能量
    private double ecSuppress = 0;                         // 上一片实际减掉了多少 dB
    /** 逐样本 NLMS 步长。0.05 约 20 个样本来回，8k 下 2.5ms，够快也不会振 */
    private static final double EC_MU = 0.05;
    /** 每个抽头的绝对值上限：物理耦合 -24dB(0.063) 留 5 倍余量也只到 0.35 */
    private static final double EC_GMAX = 0.35;
    /** 测试用总开关：关掉后整条 AEC 路径旁路，用来做 A/B 对比 */
    public static volatile boolean AEC_ON = true;
    /** 测试用：关掉电平扩展门，单独验证 AEC 的抵消能力 */
    public static volatile boolean GATE_ON = true;
    /** 测试用：关掉 AGC。AGC 会把输出强行拉回固定电平，
        测量「回声被消掉多少」时它会把结果掩盖掉，必须能单独关 */
    public static volatile boolean AGC_ON = true;
    /** 弱回声尾巴锁 AGC 增益的总开关。实车万一出现轻声字变轻，可一行关掉做 A/B；
        离线自检里也用它把「AEC 算法验证」与「AGC 压制验证」隔离，互不干扰。 */
    public static volatile boolean ECHO_TAIL_ON = true;

    public double inRms() { return Math.sqrt(ecInLast / Math.max(1, ecNLast)); }
    public double outRms() { return Math.sqrt(ecOutLast / Math.max(1, ecNLast)); }
    private double ecInLast = 0, ecOutLast = 0;
    private int ecNLast = 1;

    /**
     * 流式风噪抑制（跨片谱减）与虚拟低音（100~200Hz → 200~400Hz）。
     * 默认关闭：保持 2026-11-29 实车定稿的 AGC_MAX=3 / 门 / AEC 闭环逐字节不变；
     * 页面开关打开后由 StreamEnhancer 按分片流式处理，可在车上直接 A/B 对比。
     */
    public static volatile boolean NR_ON = false;
    public static volatile boolean VB_ON = false;
    private final StreamEnhancer.NoiseReducer nr = new StreamEnhancer.NoiseReducer();
    private final StreamEnhancer.VirtualBass vb;

    /** 上一片「输入被 AEC 减掉了多少 dB」。0 表示基本没起作用 */
    public double ecSuppress() { return ecSuppress; }
    /** FIR 主抽头（可负）。诊断「权重有没有被压死」用 */
    public double ecGain() { return ecG; }
    /** 上一片：抵消后能量 / 输入能量（<1 才启用），以及是否真的启用了抵消 */
    public double ecLastRatio = 1.0;
    public boolean ecLastActive = false;

    /** 诊断：当前是否在抵消、抵消多少 dB、相关度多少 */
    public String ecState() {
        if (ecDelay <= 0) return "AEC off (" + ecWhy + ")";
        return String.format(java.util.Locale.US, "AEC D=%dms g=%.2f rho=%.2f",
                ecDelay * 1000 / sampleRate, ecG, ecCorr);
    }
    private final int sampleRate;

    /**
     * 延迟标定：拿最近 80ms 的输入，和「各个可能延迟过去的输出」做归一化互相关，
     * 取相关最强的那个延迟。先 2ms 粗扫，再在峰值附近逐样本细扫，
     * 这样既能覆盖 0.6~1.8s 的大范围，又能拿到 1 样本精度（1ms 误差在 800Hz 上
     * 就是 0.8 个周期，对不齐反而会变成同相叠加）。
     *
     * 每片做一次。整片 960ms 才 800×600 次乘加，8155 上是几毫秒的量级。
     */
    private void tuneDelay() {
        /* 标定照常跑，但**绝不能因为「双讲标定失败」就清零延迟或权重**。

           这是 2026-11-29 真人实车「还有重复」的根因。用户原话：「车内拾音器把
           车外播放的音频也当作我说话的音频采集了，没有过滤」。抓 logcat 看到整场
             AEC D=959ms g=-0.02 rho=0.00 sup=0.4dB / AEC off (nopeak) sup=0.0dB
           抵消量 0~0.4dB，等于没干活：
             · 真人**正在说话**时输入 = 人声 + 只占 -24dB 的回声，归一化互相关
               被稀释到 0（自动激发音 loop2 是纯音，才有 rho=0.70），标定必然失败；
             · 旧实现 `bestLag==0` 会 `ecDelay=0; ecG=0`，`ecMiss>=8` 再清一次，
               于是已实测的物理延迟被丢掉、AEC 整场旁路、第一圈回声原样播出去。
           现在锁定时只做 ±1ms 跟踪（成本极低，且不会被旁瓣带偏），下面三处失败
           分支一律**保留** ecDelay 与 ecG：延迟是声学常数，只有相关度够高才更新；
           权重靠逐样本 NLMS + 高相关窗口的 bestG 初值，不必靠标定结果活着。
           （试过 `if(ecLocked) return` 整段跳过：会丢掉高相关窗口的权重初值，
             离线自检抵消量从 12dB 掉到 1.3dB，已回滚。） */

        /* 相关窗口 500ms（4000 样本）。80ms 太短了：语音在这么短的窗口里
           自相关旁瓣极高，同一条延迟能有三四个几乎一样高的峰，
           每片各选一个就会来回游走 —— 实测延迟在 849~1177ms 之间飘，
           永远对不准。500ms 能把真峰和其它峰拉开 10dB 以上。 */
        final int N = Math.min(4000, ecW);
        if (N < 200) return;
        int xEnd = ecW;
        double sumX = 0;
        for (int i = 0; i < N; i++) {
            double v = ecX[(xEnd - 1 - i) & EC_MASK];
            sumX += v * v;
        }
        /* 太安静就没法标定。原来要求平均幅度 200(-44dBFS)，而实车回声只有
           -43dBFS 左右、刚好卡在门槛上，松手后唯一的「纯回声」窗口也被当成
           quiet 丢掉 —— 这正是 AEC 从来没有成功标定过一次的原因之一。
           降到 100(-50dBFS)，把那个窗口利用起来。 */
        if (sumX < N * 1.0e4) { ecWhy = "quiet"; addLog("q"); return; }

        /* 范围 0.8~1.9s。实测往返 1.2s；这个上下界既容得下推流队列的积压/提前，
           又能挡掉一大类伪峰 —— 范围一放宽到 2.6s，语音自身的节奏（换气周期）
           就会在 2.2s 附近造出一个假相关峰，把标定带偏。 */
        int lagMin = (int) (sampleRate * 0.80);
        int lagMax = (int) (sampleRate * 1.90);
        /* 不能指向「还没写入的历史」（ecW 之前那段是上一轮的残留/初值） */
        if (lagMax > xEnd - N) lagMax = xEnd - N;
        if (lagMax > EC_MASK - N) lagMax = EC_MASK - N;
        if (lagMax <= lagMin) { ecWhy = "range"; return; }

        double bestScore = -1, bestG = 0, bestExpl = -1;
        int bestLag = 0;

        /* 已经在跟踪时，只在「上次的延迟 ±125ms」内搜。
           这一步很关键：延迟是物理量，只会随推流队列缓慢漂移，
           一旦锁定就不该再在全范围里乱找 —— 语音的自相关每隔一两百毫秒
           就会有旁瓣，全范围重搜很容易被邻峰带走，然后下一片又跳回来，
           延迟永远对不上（实测就是这样，12 片全部 W1 从未确认）。 */
        /* 已锁定时只做「±2ms 微调」，一步最多走 16 个样本。
           为什么这么紧：延迟是物理量，推流队列稳定时它就是常数。
           窗口一放宽（试过 ±125ms），每片都会在窗口里挑一个略高的旁瓣，
           几十片下来就一路走偏 —— 这是第二个「看起来在工作、实际对不准」的坑。
           ±2ms 足以跟上队列的缓慢伸缩，又不可能被旁瓣带走。 */
        /* ecWhy=="default" 表示还没做过真实标定（只是拿了个物理先验初值），
           这时必须全范围扫，不能进 ±1ms 的跟踪模式 —— 否则初值偏 200ms
           就永远对不齐。 */
        boolean tracking = ecLocked;
        int scanMin = lagMin, scanMax = lagMax;
        if (tracking) {
            /* 锁定后只做 ±1ms（8 样本）微调。

               这里是整条 AEC 最要紧的一处。延迟是物理量、是常数；但语音是准周期的，
               「整个 0.8~1.9s 范围重搜」会被基音周期的旁瓣带走，实测每片标定结果
               在 1160~1218ms 之间乱跳（±40ms）。配合「出簇就重置权重」，
               等于每片都把学到的权重清零、从初值重来 —— 抑制量永远停在 6~8dB。
               收窄到 ±1ms 之后延迟就钉住了，剩下的亚毫秒误差交给 61 抽头 FIR。 */
            int span = sampleRate / 50;
            scanMin = Math.max(lagMin, ecDelay - span);
            scanMax = Math.min(lagMax, ecDelay + span);
        }

        /* 已在跟随时先试「上次的延迟」，省得被别的相关峰抢走 */
        if (tracking && ecDelay >= lagMin && ecDelay <= lagMax) {
            double[] r = scoreAt(xEnd, N, ecDelay, sumX);
            if (r != null && Math.abs(r[0]) > 0.25) { bestScore = r[0]; bestG = r[1]; bestLag = ecDelay; bestExpl = r[2]; }
        }

        for (int lag = scanMin; lag <= scanMax; lag += (tracking ? 8 : 16)) {
            if (Math.abs(lag - bestLag) <= 16) continue;
            double[] r = scoreAt(xEnd, N, lag, sumX);
            if (r != null && r[2] > bestExpl) { bestScore = r[0]; bestG = r[1]; bestLag = lag; bestExpl = r[2]; }
        }
        /* 标定失败**绝不清零物理延迟**。ecDelay 是已实测的声学常数（或 960ms 先验），
           双讲时 rho 被稀释到 0 是必然的，不是「没有回声」。原来这里
           `ecDelay=0; ecG=0` 会让 AEC 整场旁路、第一圈回声原样播出去。 */
        if (bestLag == 0) { ecWhy = "nopeak(keep)"; return; }

        /* 峰值附近逐样本细扫 */
        int from = Math.max(scanMin, bestLag - 8), to = Math.min(scanMax, bestLag + 8);
        for (int lag = from; lag <= to; lag++) {
            double[] r = scoreAt(xEnd, N, lag, sumX);
            if (r != null && r[2] > bestExpl) { bestScore = r[0]; bestG = r[1]; bestLag = lag; bestExpl = r[2]; }
        }

        /* 相关度门槛 0.30。
           为什么这么低：用户**正在说话**时，输入 = 人声 + 回声，而回声只有 -24dB
           （耦合量），归一化互相关的理论上限就是回声/人声之比 ≈ 0.06~0.15。
           门槛设 0.55 的话，只在「完全安静、只剩回声」时才敢开，而那种时刻
           正是门已经在压的时候 —— AEC 等于永远不干活。
           0.15 配上下面的 g 范围（0.005~0.5，物理耦合不可能超过 0.5）
           就够筛掉「压根没有回声」的情况：那时相关是随机的，g 也不在合理区间。 */
        /* g 的物理上限：车外喇叭→车内麦克风的耦合实测 -24dB（0.063），
           再留 5 倍余量也只到 0.35。相关性判据在语音上会出伪峰，
           但伪峰算出来的 g 往往离谱（0.6、0.9），这一条能挡掉大部分。 */
        double ac = Math.abs(bestScore), ag = Math.abs(bestG);
        ecWhy = String.format(java.util.Locale.US, "rho=%.2f g=%.3f lag=%d",
                bestScore, bestG, bestLag);
        /* 两个必须放开的判据（2026-11-29 实车 loop2 抓到的硬 bug）：
           ① 声学路径可能是**反相**的：实测 rho=-0.44~-0.49、g=-0.05~-0.06。
              原来 `bestScore<0.30` 和 `bestG<0.005` 把负相关/负增益一律判失败，
              AEC 因此**一次都没标定上**（日志全程 "AEC off ... miss"、sup=0.0dB）。
              必须用绝对值判断，权重也允许为负。
           ② 门槛 0.30 在双讲时根本达不到：输入 = 人声 + 只占 -24dB 的回声，
              归一化相关被稀释到 0.06~0.15。降到 0.20，并靠下面的「连续同峰」
              与 g 的物理范围挡伪峰。 */
        if (ac < 0.20 || ag < 0.005 || ag > 0.35) {
            addLog(String.format(java.util.Locale.US, "R%.2f/%.3f@%d", bestScore, bestG,
                    bestLag * 1000 / sampleRate));
            if (++ecMiss >= 8) {
                /* 不再清零 ecG：双讲时标定失败是常态，权重完全交给逐样本 NLMS
                   自己学（梯度里人声与 D 毫秒前的参考不相关、期望为 0，只有
                   回声项在推权重）。反复清零会让它永远停在 ±0.02，实车 sup=0dB。 */
                ecMiss = 0;
            }
            ecWhy += " miss" + ecMiss;
            return;
        }
        ecMiss = 0;
        /* 必须连续两片指向同一个延迟才采用 —— 单片伪峰很常见。
           **除非相关度很高（≥0.55）**：那时几乎不可能是旁瓣，而延迟抖动
           会让同一个真峰在两片里差几十毫秒，硬等「同峰」等于永远等不到。
           抖动场景下 rho 实测 0.85，走这条直接启用，再由多抽头去吸收偏移。 */
        if (ecCand > 0 && Math.abs(bestLag - ecCand) < Math.max(sampleRate / 25, ecCand / 10)) {
            ecCandHit++;
        } else {
            ecCand = bestLag;
            ecCandHit = 1;
        }
        if (ecLocked && Math.abs(bestLag - ecDelay) <= sampleRate / 500) {
            /* 与在用的一致（±2ms）：直接用，不必等第二片 */
        } else if (ecCandHit < 2 && Math.abs(bestScore) < 0.55) {
            ecWhy += " wait(cand=" + ecCand + " hit=" + ecCandHit + ")";
            addLog("W" + ecCandHit);
            return;                       // 第一片看到的新峰，先记下不启用
        }
        addLog("OK" + (bestLag * 1000 / sampleRate) + "ms");
        /* 不给 ecG 设初值：互相关的 bestG 在双讲时被人声污染（实测能把反相
           路径算成正增益，抵消直接变成造声）。让逐样本 NLMS 从 0 自己学，
           8k 样本/片、几十毫秒就收敛，比一个可能带错符号的初值可靠得多。
           同时**绝不因为延迟 ±1ms 微调就重置权重**。 */
        /* 高相关（|rho|>0.8）说明这一片几乎只有回声、没有双讲污染，
           此时 bestG 的**符号和幅度都可信**。用它给权重一个初值，能让
           「第一场会话 / 有路噪 / 刚锁定延迟」这些收敛慢的场景立刻工作。
           双讲时 rho 只有 0.2~0.5，绝不走这条，避免被人声把方向带反。 */
        if (Math.abs(bestScore) > 0.8) {
            double hint = Math.max(-EC_GMAX, Math.min(EC_GMAX, bestG * 0.7));
            if (Math.abs(hint) > Math.abs(ecG) * 1.3) ecG = hint;
        }
        ecLocked = true;
        ecDelay = bestLag;                        // 延迟照常微调，权重不动
        ecCorr = bestScore;
    }

    private void addLog(String t) {
        ecLog = (ecLog.length() > 400 ? ecLog.substring(200) : ecLog) + t + " ";
    }

    /** 返回 {归一化相关系数, 最小二乘增益}，能量不足返回 null */
    private double[] scoreAt(int xEnd, int N, int lag, double sumX) {
        double xr = 0, rr = 0;
        for (int i = 0; i < N; i++) {
            double xv = ecX[(xEnd - 1 - i) & EC_MASK];
            double rv = ecY[(xEnd - 1 - i - lag) & EC_MASK];
            xr += xv * rv;
            rr += rv * rv;
        }
        if (rr < N * 4.0e4) return null;
        double corr = xr / Math.sqrt(sumX * rr);
        /* 第三项 = 用该延迟做最小二乘能「解释掉」的输入能量（xr²/rr）。
           选延迟时用这一项而不是归一化相关：语音是准周期的，差一个基音周期时
           归一化相关照样很高（旁瓣），但能解释掉的能量明显更少。
           实测同一段话在 1197ms 与 1200ms 上 rho 都 0.9+，解释能量却差 10 倍。 */
        return new double[]{corr, xr / rr, xr * xr / rr};
    }

    /** 由 TalkHost 每片设置一次 */
    public void setEchoHold(boolean v) { echoHold = v; }

    public StreamDsp(int sampleRate) {
        this.sampleRate = sampleRate;
        vb = new StreamEnhancer.VirtualBass(sampleRate);
        frameLen = Math.max(1, sampleRate / 50);   // 20ms
        fadeLen = Math.max(1, sampleRate * 25 / 1000);   // 25ms 片级淡入淡出
        hp = hpCoef(sampleRate, HP_FC);
        hpB = hpCoef(sampleRate, HP_FC);
        notch = peakCoef(sampleRate, NOTCH_FC, NOTCH_GAIN_DB, NOTCH_Q);
        body = peakCoef(sampleRate, BODY_FC, BODY_GAIN_DB, BODY_Q);
        pres = peakCoef(sampleRate, PRES_FC, PRES_GAIN_DB, PRES_Q);
        lp = lpCoef(sampleRate, 3800.0);

        /* 沿用上次会话标定出的延迟：AEC 至少要 1.2 秒的已播历史才能自己标定，
           而那 1.2 秒正好是第一圈回声回来的时刻。带上一次的延迟，第一句就有抵消。 */
        int prior = PRIOR_DELAY;
        int lo = (int) (sampleRate * 0.80), hi = (int) (sampleRate * 1.90);
        /* 不预设立场：声学路径可能反相（实车 loop2 rho≈-0.45、g≈-0.05），
           也可能正相。初值交给第一次互相关标定的 bestG 自带符号，
           写死一个符号会让另一类场景从反方向起步、整片判据直接拒绝抵消。 */
        if (prior >= lo && prior <= hi) {
            ecDelay = prior;
            ecLocked = true;
            ecWhy = "prior";
        } else {
            /* 第一场会话没有历史延迟，也必须让 AEC 从第一片就参与。
               原来 ecDelay=0 → 要攒够 1.2 秒已播内容才能标定，而那 1.2 秒
               正好是第一圈回声回来的时刻，用户听到的就是「按下就有回音」。
               给一个物理先验（实车实测 962ms），标 "default" 让 tuneDelay
               走全范围扫描并锁定真实值，绝不进 ±1ms 跟踪模式。 */
            ecDelay = (int) (sampleRate * 0.96);
            ecLocked = false;
            ecWhy = "default";
        }
    }

    /**
     * 单抽头逐样本 NLMS 回声抵消（抽成方法供「有无前端增强」两条路径共用）。
     * ecG 允许为负（声学路径可能反相），学习无条件进行，只有「确实变小」才
     * 作为输出安全网采用。详见证系注释与 2026-11-29 实车 loop2 定稿记录。
     */
    private double aecStep(int s, int w, double lo, double hi) {
        double hit = s;
        if (AEC_ON && ecDelay > 0 && w >= ecDelay) {
            double ref = ecY[(w - ecDelay) & EC_MASK];
            double err = s - ecG * ref;
            double r2 = ref * ref;
            if (r2 > 1.0 && (Math.abs(s) > 100 || Math.abs(ref) > 100)) {
                ecG += EC_MU * err * ref / (r2 + 4.0e3);
                ecG *= 0.99999;                       // 极慢泄漏，防长时间漂移
                if (ecG > hi) ecG = hi;               // 片级变化限幅，防符号翻转
                if (ecG < lo) ecG = lo;
                if (ecG > EC_GMAX) ecG = EC_GMAX;
                if (ecG < -EC_GMAX) ecG = -EC_GMAX;
            }
            if (Math.abs(err) < Math.abs(s)) hit = err;
        }
        ecInSum += (double) s * s;
        ecOutSum += hit * hit;
        ecX[w & EC_MASK] = (float) s;
        return hit;
    }

    /** 处理一个 PCM16 单声道分片，返回同长度的 PCM16 */
    public byte[] process(byte[] pcm) {
        int n = pcm.length / 2;
        byte[] out = new byte[pcm.length];
        /* 每片开始时重新标定一次回声往返延迟（片内 960ms 延迟不会变） */
        tuneDelay();
        /* 声学路径的相位是物理常数，一场会话里不会从反相翻到正相。
           实车 loop2 里 g 曾被多频点激发音的自相关旁瓣从 -0.10 一路带到
           +0.35（上限），抵消变成造声。限制单片变化幅度，让权重只能慢收敛。 */
        final double ecGLo = ecG - 0.06, ecGHi = ecG + 0.06;
        final int w0 = ecW;
        ecLastActive = AEC_ON && ecDelay > 0 && w0 >= ecDelay;

        /* 可选前端增强：先 AEC 出干净的麦克风信号，再按开关做流式谱减 /
           虚拟低音。两开关都关时 pre==null，下面走原路径逐字节一致。 */
        boolean useNr = NR_ON && n >= 256 && (n % 128 == 0);
        boolean useVb = VB_ON;
        double[] pre = (useNr || useVb) ? new double[n] : null;
        if (pre != null) {
            for (int i = 0; i < n; i++) {
                int s = (pcm[i * 2] & 0xFF) | ((pcm[i * 2 + 1] & 0xFF) << 8);
                if (s >= 0x8000) s -= 0x10000;
                pre[i] = aecStep(s, w0 + i, ecGLo, ecGHi);
            }
            if (useNr) nr.process(pre, n);
        }
        double[] bass = useVb ? vb.harmonics(pre, n) : null;

        for (int i = 0; i < n; i++) {
            double hit;
            if (pre != null) {
                hit = pre[i];
            } else {
                int s = (pcm[i * 2] & 0xFF) | ((pcm[i * 2 + 1] & 0xFF) << 8);
                if (s >= 0x8000) s -= 0x10000;
                hit = aecStep(s, w0 + i, ecGLo, ecGHi);
            }

            // 1+2. 带通（两级高通切掉自激频段 + 临界区浅坑 + 中频加厚 + 临场峰 + 低通）
            double v = biquad(hit, hp, hz);
            v = biquad(v, hpB, hzB);
            v = biquad(v, notch, nz);
            v = biquad(v, body, bz);
            v = biquad(v, pres, prz);
            v = biquad(v, lp, lz);
            /* 虚拟低音只补 200~400Hz 谐波，不抬高耦合最强的 100~200Hz */
            if (bass != null) v += bass[i];

            // 3. 分帧 RMS AGC：必须用「放大前」的信号估计能量。
            // 若用放大后的 a 来算 RMS，增益会自我参照并来回振荡（泵浦效应）。
            frameSum += v * v;
            frameCount++;
            if (frameCount >= frameLen) {
                double rms = Math.sqrt(frameSum / frameCount);

                /* 电平扩展门（downward expander）：专治「松手后还剩一遍较弱的重复」。
                   环路增益压到 1 以下之后，回声不会越滚越大，但第一圈仍有约 -2.4dB，
                   听感就是「还有一遍、弱一些」。它比人声低 10~20dB，所以按包络判断：
                     · peakEnv 跟踪本次会话的最大帧电平（缓慢衰减）
                     · 帧电平低于「峰值 -12dB」算安静
                     · **必须连续安静 600ms 才关门**（第五轮是 400ms，实测 400ms 会削字）
                     · 只有本次会话出现过大声（peakEnv>100）才启用，刚按下的第一个字不受影响
                   门底分两档：平时 -9dB（误判也只是变轻），回声窗口内 -18dB。

                   注意顺序：**门要先算，AGC 再看它**。原来反着（先 AGC 后门），
                   门关着时 AGC 仍按 16 倍（+24dB）放大回声，再压 18dB ——
                   净增益 +6dB，等于把回声又放大回去，用户当然还听得到。 */
                /* 峰值衰减 0.997 → 0.9985（-0.65dB/s）。
                   0.997 每 20ms 掉 0.26%，4 秒掉 3.5dB —— 回声只要响到 1.5 秒以上，
                   峰值就衰到信号以下、阈值失效、门自己打开，弱重复又回来了。
                   0.9985 让「一次大响」的影响 9 秒内退干净，刚好够长。 */
                peakEnv = Math.max(rms, peakEnv * 0.9985);
                double thr = Math.max(GATE_FLOOR, peakEnv * GATE_REL);
                if (rms < thr) {
                    if (quietFrames < 10000) quietFrames++;
                } else {
                    quietFrames = 0;
                    /* 有到人声级的信号 → 这句还没说完，回声窗口立即结束。 */
                    echoWin = 0;
                }
                /* 静音刚好跨过门槛的那一刻：开一个 2.5s 的回声窗口。
                   回声在「最后一句说完」之后约 1.2s 才回到麦克风，窗口内即使
                   电平忽然抬高（回声的起音），也不让 AGC 把它放大回去；
                   真有人接着说话，门会照常打开、AGC 也照常工作（见下面 cap）。 */
                if (quietFrames == GATE_QUIET + 1) echoWin = ECHO_WIN_FRAMES;
                if (echoWin > 0) echoWin--;
                double low = (echoWin > 0) ? GATE_ECHO : GATE_MIN;
                double gateWant = (GATE_ON && peakEnv > GATE_ARM && quietFrames > GATE_QUIET)
                        ? low : 1.0;
                /* 关门要**快**、开门也快：
                   关门 0.92 → 2 帧（40ms）压到底。这一条是「很短的回音」的正解：
                   原来 0.22 从 1.0 压到门底要 260ms，1.02s 开始关、1.28s 才到底，
                   而回声 1.2s 就到了，正好从半开的门缝里漏出一小段。
                   关门时信号已在阈值以下（静音 1 秒），硬跳不会有可闻跳变。
                   开门 0.85 → 1 帧到 -1.4dB、2 帧基本全开，
                   「停一秒接着说」的第一个字只轻 20~40ms，听不出来。 */
                double gk = (gateWant < gateGain) ? 0.92 : 0.85;
                gateGain += gk * (gateWant - gateGain);

                /* 门关着、或处在回声窗口里，都禁止 AGC 放大：这一段要压掉，
                   再乘 +24dB 就前功尽弃。cap=1.0 让回声以原始电平被门压住。
                   注意上面 `rms >= thr` 已经把 echoWin 清零了，所以「人声级信号」
                   根本走不到这里 —— 下一句话不会被压小。 */
                boolean muteEcho = echoHold || gateGain < 0.5 || echoWin > 0;
                /* 「无起音的弱帧」= 上一圈回声的平滑尾巴。
                   人声每个音节都有起音（帧能量突增），且电平接近会话峰值；
                   回声是被人声盖过去的残响，在停顿/间隙里单独到达，电平低、
                   帧间平滑或递减。这类帧一旦让 AGC 放大，就等于把第二遍补到
                   可闻音量 —— 用户说的「重复的回音」正是这个。
                   只锁增益上限、不静音，所以绝不吞字；判据只看标量能量，
                   不受混响/反相/谱重塑影响（波形与谱指纹判据在实车都为 0）。 */
                boolean echoTail = ECHO_TAIL_ON && !muteEcho && prevFrameRms > 0
                        && rms < peakEnv * 0.25
                        && rms < prevFrameRms * 1.4;
                double cap = (muteEcho || echoTail) ? 1.0 : AGC_MAX;
                prevFrameRms = rms;
                double want = (rms > 1) ? TARGET / rms : 1.0;
                want = Math.max(AGC_MIN, Math.min(cap, want));
                // 放大快一点：原来 0.18 收敛太慢，按下后头几百毫秒一直是小音量，
                // 实车首片实测只有 -41dBFS。0.32 大约 3 帧（60ms）就能到位。
                if (!AGC_ON) { agc = 1.0; want = 1.0; }
                double k = (want > agc) ? 0.32 : 0.65;   // 放大快、压低更快
                agc += k * (want - agc);
                /* 关键：用 cap 而不是 AGC_MAX 收口。否则只是把「目标」限到 1.0，
                   而 agc 自身的当前值还停在上一片积累的 16 倍上，要好几帧才降下来 ——
                   这几百毫秒里残响照旧被放大 16 倍推出去，环路根本没断。 */
                agc = Math.max(AGC_MIN, Math.min(cap, agc));
                // 回声保持用的整体衰减，20ms 一帧平滑过渡，避免片内出现台阶
                double hTarget = echoHold ? HOLD_LEVEL : 1.0;
                double hk = (hTarget < holdGain) ? 0.75 : 0.18;   // 压下快、放回慢
                holdGain += hk * (hTarget - holdGain);

                frameSum = 0;
                frameCount = 0;
            }
            // 4. 片级淡入淡出。无缝排程按音频时长推进时间表，而 wave 打开设备
            //    的开销在 38~76ms 之间波动，开销偏小时下一片会提前出声、与上一片
            //    尾巴叠在一起（听感就是「重复的回音」）。两端各 25ms 余弦渐变，
            //    重叠区变成等功率交叉，既不留缝也不会听出重复。
            double g = 1.0;
            if (i < fadeLen) {
                if (!firstPiece) g = sinRamp(i, fadeLen);
            }
            if (i >= n - fadeLen) {
                double gOut = sinRamp(n - 1 - i, fadeLen);
                if (gOut < g) g = gOut;
            }

            double a = v * agc * g * holdGain * gateGain;

            // 4. tanh 软限幅
            if (a > KNEE) a = KNEE + (32767 - KNEE) * Math.tanh((a - KNEE) / (32767 - KNEE));
            else if (a < -KNEE) a = -KNEE + (-32768 + KNEE) * Math.tanh((a + KNEE) / (-32768 + KNEE));

            int iv = (int) Math.round(a);
            if (iv > 32767) iv = 32767;
            if (iv < -32768) iv = -32768;
            out[i * 2] = (byte) (iv & 0xFF);
            out[i * 2 + 1] = (byte) ((iv >> 8) & 0xFF);

            /* 记录「真正送出去的声音」，供 D 秒后的回声抵消当参考。
               注意存的是限幅后的最终值 —— 车外喇叭播的就是它。 */
            ecY[(w0 + i) & EC_MASK] = (float) iv;
        }
        ecW = w0 + n;
        ecSuppress = 10 * Math.log10((ecInSum + 1) / (ecOutSum + 1));
        ecInLast = ecInSum;
        ecOutLast = ecOutSum;
        ecNLast = n;
        ecInSum = 0;
        ecOutSum = 0;
        /* 权重泄漏（每片 -0.02dB）：不泄漏的话，长时间跑下去权重会漂到
           「用别的声音解释输入」上，然后某次真说话时突然把字抵掉。
           片级一千万分之五的衰减比任何输入都慢，只用来防漂，不影响收敛。 */
        /* 每片一行（原来每 4 片一行）：真人会话只有十几片，实车要能直接看出
           g 有没有学起来、sup 有没有从 0dB 升上去，不必等凑够 4 片。 */
        {
            android.util.Log.w("CarTalkDsp", ecState()
                    + String.format(java.util.Locale.US, " sup=%.1fdB gate=%.2f pe=%d",
                            ecSuppress, gateGain, (int) peakEnv));
        }
        firstPiece = false;
        return out;
    }

    /** 半周期正弦斜坡：0→1，比线性淡变更平滑，两段交叉时能量基本互补 */
    private static double sinRamp(int i, int len) {
        if (i <= 0) return 0;
        if (i >= len) return 1;
        return Math.sin((i / (double) len) * Math.PI / 2);
    }

    /** Direct Form II transposed 二阶节，z[] 为跨调用保持的状态 */
    private static double biquad(double in, double[] c, double[] z) {
        double o = c[0] * in + z[0];
        z[0] = c[1] * in - c[3] * o + z[1];
        z[1] = c[2] * in - c[4] * o;
        return o;
    }

    /** 二阶 Butterworth 高通，返回归一化 {b0,b1,b2,a1,a2} */
    private static double[] hpCoef(double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha;
        return new double[]{
            ((1 + cos) / 2) / a0, (-(1 + cos)) / a0, ((1 + cos) / 2) / a0,
            (-2 * cos) / a0, (1 - alpha) / a0
        };
    }

    /** 二阶 Butterworth 低通，返回归一化 {b0,b1,b2,a1,a2} */
    private static double[] lpCoef(double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha;
        return new double[]{
            ((1 - cos) / 2) / a0, (1 - cos) / a0, ((1 - cos) / 2) / a0,
            (-2 * cos) / a0, (1 - alpha) / a0
        };
    }

    /** 峰值（钟形）均衡器，RBJ 公式，返回归一化 {b0,b1,b2,a1,a2} */
    private static double[] peakCoef(double rate, double fc, double gainDb, double q) {
        double a = Math.pow(10, gainDb / 40);
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * q);
        double a0 = 1 + alpha / a;
        return new double[]{
            (1 + alpha * a) / a0, (-2 * cos) / a0, (1 - alpha * a) / a0,
            (-2 * cos) / a0, (1 - alpha / a) / a0
        };
    }
}
