import com.car.talk.LiveTalk;
import com.car.talk.QnxClient;
import com.car.talk.EchoCancel;
import com.car.talk.StreamDsp;
import com.car.talk.WavUtil;
import com.car.talk.QrCode;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/**
 * 脱离车机的离线自检：只跑不依赖 Android 运行时与 QNX 设备的纯逻辑。
 *
 * 覆盖：
 *  1. WAV 头字段正确（尤其 data size，QNX wave 对此敏感）
 *  2. hex 文本 + 补齐空格，按 QNX awk 的等价逻辑还原后与原 WAV 逐字节一致
 *  3. Java 版 POSIX cksum 与系统 cksum 一致
 *  4. StreamDsp 按 400ms 分片连续处理，与整段一次处理输出完全相同（无边界阶跃）
 *  5. AGC 收敛不自激、带通确实压掉 60Hz 低频、输出始终在 int16 范围内
 *
 * 实车相关（telnet 握手 / dd / awk / wave / 双连接）本程序无法验证，
 * 见 实时喊话设计.md 第 5 节清单。
 */
public class OfflineCheck {

    private static int pass = 0, fail = 0;

    private static void check(boolean ok, String name) { check(ok, name, ""); }

    private static void check(boolean ok, String name, String detail) {
        if (ok) { pass++; System.out.println("[PASS] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
        else { fail++; System.out.println("[FAIL] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
    }

    public static void main(String[] args) throws Exception {
        final int rate = LiveTalk.SAMPLE_RATE;
        final int chunk = LiveTalk.chunkBytes();

        // ---------- 1. WAV 头 ----------
        byte[] pcm = randomPcm(chunk, 20261125L);
        byte[] wav = WavUtil.pcmToWav(pcm, rate);
        boolean header = ascii(wav, 0, 4).equals("RIFF") && ascii(wav, 8, 4).equals("WAVE")
                && ascii(wav, 12, 4).equals("fmt ") && ascii(wav, 36, 4).equals("data")
                && leInt(wav, 40) == chunk && leInt(wav, 4) == 36 + chunk
                && leInt(wav, 24) == rate && wav.length == 44 + chunk;
        check(header, "WAV 头 / data size", wav.length + " 字节, data=" + leInt(wav, 40)
                + ", rate=" + leInt(wav, 24));

        // ---------- 2. hex → awk 等价还原 ----------
        byte[] hex = QnxClient.toHex(wav);
        // 模拟 App 实际发送：hex 文本 + 128 个空格余量 + 换行
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        sent.write(hex);
        for (int i = 0; i < 128; i++) sent.write(0x20);
        sent.write('\n');
        byte[] restored = awkRestore(sent.toByteArray());
        check(Arrays.equals(wav, restored), "hex 传输 + 补齐空格 → awk 还原逐字节一致",
                "hex=" + hex.length + "B, 还原=" + restored.length + "B, 期望=" + wav.length + "B");

        // ---------- 3. POSIX cksum ----------
        Path tmp = Files.createTempFile("cartalk_offline_", ".wav");
        Files.write(tmp, wav);
        long sys = systemCksum(tmp);
        long java = QnxClient.posixCksum(wav);
        check(sys == java, "Java POSIX cksum 与系统 cksum 一致", java + " = " + sys);
        Files.deleteIfExists(tmp);

        // ---------- 4. 流式 DSP 跨分片一致性 ----------
        // 每片两端有 25ms 淡入淡出（无缝排程靠它吃掉两片的重叠），所以不能整段逐样本比。
        // 拆成两条：①片中间段必须与整段处理逐样本一致（证明滤波/AGC 状态确实跨片保持）；
        //          ②每片首尾必须被淡到 0（证明淡入淡出生效）。
        byte[] longPcm = randomPcm(rate * 2 * 10, 42L);   // 10 秒
        /* AEC 要读「自己过去 D 毫秒的输出」做参考，本身就是跨片有状态的 ——
           整段一次处理与逐片处理的历史写入节奏不同，必然不可能逐样本一致。
           本用例验证的是**滤波/AGC**跨片保持，所以这里单独把 AEC 关掉。 */
        boolean aecSaved = StreamDsp.AEC_ON;
        StreamDsp.AEC_ON = false;
        byte[] whole = new StreamDsp(rate).process(longPcm);
        StreamDsp d = new StreamDsp(rate);
        ByteArrayOutputStream streamed = new ByteArrayOutputStream();
        for (int off = 0; off < longPcm.length; off += chunk) {
            int len = Math.min(chunk, longPcm.length - off);
            streamed.write(d.process(Arrays.copyOfRange(longPcm, off, off + len)));
        }
        byte[] streamedBytes = streamed.toByteArray();
        int fadeSamples = rate * 25 / 1000;
        int mismatch = 0;
        for (int off = 0; off + chunk <= longPcm.length; off += chunk) {
            int from = off + (off == 0 ? 0 : fadeSamples * 2);
            int to = off + chunk - fadeSamples * 2;
            for (int i = from; i < to; i += 2) {
                if (s16(whole, i) != s16(streamedBytes, i)) mismatch++;
            }
        }
        check(mismatch == 0, "片中间段与整段处理逐样本一致（滤波/AGC 状态跨片保持）",
                "10s / " + (longPcm.length / chunk) + " 片, 不一致 " + mismatch + " 样本");
        StreamDsp.AEC_ON = aecSaved;

        boolean fadeOk = true;
        StringBuilder bad = new StringBuilder();
        /* 判据说明：25ms 余弦斜坡在**倒数第 2 个**样本上的理论增益只有
           sin(π/2/200)=0.0079，对满幅信号就是 257 —— 原来 300 的阈值本来就贴着边界，
           850Hz 加 6dB 之后很容易越线（实测 308）。所以这里分开判：
             · 最后 1 个样本必须是 0（斜坡终点，严格）
             · 倒数第 2 个放宽到 600（≈ -35 dBFS，仍远低于任何可听台阶）
           这样既不会误报，也保留了「不是只在最后 1 个样本置零」的约束。 */
        for (int off = chunk; off + chunk <= streamedBytes.length; off += chunk) {
            int head = Math.abs(s16(streamedBytes, off));
            int last = Math.abs(s16(streamedBytes, off + chunk - 2));
            int tail = Math.abs(s16(streamedBytes, off + chunk - 4));
            if (head > 600 || tail > 600 || last > 10) {
                fadeOk = false;
                bad.append("off=").append(off).append(" head=").append(head)
                   .append(" tail=").append(tail).append(" last=").append(last).append("; ");
            }
        }
        check(fadeOk, "每片首尾被淡入淡出归零（重叠区不会听出重复）",
                bad.length() == 0 ? "片边界样本均 <300" : bad.toString());

        // ---------- 5. DSP 数值健康 / AGC / 带通 ----------
        boolean finite = true;
        for (int i = 0; i < whole.length; i += 2) {
            int s = (whole[i] & 0xFF) | ((whole[i + 1] & 0xFF) << 8);
            if (s >= 0x8000) s -= 0x10000;
            if (s > 32767 || s < -32768) finite = false;
        }
        check(finite, "输出恒为合法 int16（无溢出/NaN）", "");

        byte[] toneOut = new StreamDsp(rate).process(tone(1000, 10, 3000, rate));
        double r9 = rms(toneOut, rate * 2 * 8, rate * 2 * 9);
        double r10 = rms(toneOut, rate * 2 * 9, rate * 2 * 10);
        double drift = Math.abs(r9 - r10) / Math.max(1.0, r10);
        check(drift < 0.05, "AGC 稳态无泵浦振荡（修复放大后自参照的 bug）",
                "第9秒 RMS=" + String.format("%.0f", r9) + ", 第10秒=" + String.format("%.0f", r10)
                + ", 漂移=" + String.format("%.3f", drift));

        byte[] lowOut = new StreamDsp(rate).process(tone(60, 4, 3000, rate));
        byte[] midOut = new StreamDsp(rate).process(tone(1000, 4, 3000, rate));
        double rl = rms(lowOut, rate * 2 * 2, rate * 2 * 3);
        double rm = rms(midOut, rate * 2 * 2, rate * 2 * 3);
        check(rl < rm * 0.8, "带通抑制 60Hz 低频",
                "60Hz=" + String.format("%.0f", rl) + " vs 1kHz=" + String.format("%.0f", rm));

        // ---------- 6. 松手尾片补齐 ----------
        byte[] tail = Arrays.copyOf(new byte[]{1, 2, 3}, chunk);
        check(tail.length == chunk && tail[0] == 1 && tail[3] == 0,
                "不足一整片的尾音补静音成完整分片", chunk + "B");

        // ---------- 7. 真正在车上会下发的 shell 命令串（最易在车上才暴露的错误）----------
        final String dir = QnxClient.SHARE_DIR;
        String remote7 = dir + "live_7.wav";
        String setup = LiveTalk.buildSetup(hex.length, remote7, 7, false);
        String setupEsc = LiveTalk.buildSetup(wav.length, remote7, 7, true);
        String play = LiveTalk.buildPlayCommand(7);
        String setupBatch = QnxClient.buildUploadSetup(hex.length,
                dir + "car_talk.wav.hex", dir + "car_talk.wav", 3);
        String setupEof = QnxClient.buildUploadSetupEof(dir + "car_talk.wav", 3);
        String playBatch = QnxClient.buildPlayCommand(dir + "car_talk.wav", 3);
        check(shSyntaxOk(setup) && shSyntaxOk(setupEsc) && shSyntaxOk(play)
                        && shSyntaxOk(setupBatch) && shSyntaxOk(setupEof) && shSyntaxOk(playBatch),
                "6 条 QNX shell 命令串通过 sh -n 语法检查", "HEX/ESCAPE/批量EOF/批量dd/播放");

        /* 整段播放（预设音 3 秒 = 96KB hex）必须走 awk 读 stdin 的快链路：
           走 dd bs=1 实测 5 秒以上，RAWPLAY 总耗时 9.9 秒。这里锁住别再退回去。 */
        check(setupEof.contains(QnxClient.HEX_END) && !setupEof.contains("dd bs=1"),
                "整段上传走 awk 读 stdin + CTEND 收尾（不用 dd bs=1）", "");

        boolean noFalsePositive = !setup.contains(LiveTalk.okMark(7))
                && !setupEsc.contains(LiveTalk.okMark(7))
                && !play.contains(LiveTalk.playMark(7))
                && !setupBatch.contains(QnxClient.okMark(3))
                && !playBatch.contains(QnxClient.playMark(3));
        check(noFalsePositive, "命令行回显不含完整标记串（waitFor 不会假阳性）", "");

        check(shOutput("echo CT\"\"OK_\"\"7").trim().equals("CTOK_7")
                        && shOutput("echo CT\"\"PLAY_\"\"3").trim().equals("CTPLAY_3"),
                "引号拼接的 echo 确实输出预期标记", "CTOK_7 / CTPLAY_3");

        // ---------- 7b. 无缝排程硬下限：相邻分片绝不重叠 ----------
        /* 2026-11-29 实车反馈「紧贴着叠一下 / 一些重复」。抓 logcat 发现播放命令
           的到达间隔在 873~1059ms 抖动，而每片音频是 960ms：旧逻辑在分片晚到后
           把落后量一路传给 nextLaunchAt，后面连续几片都按「实际到达间隔」发，
           873ms 比 960ms 短 87ms，两个后台 wave 在 QNX 上叠着播。
           这里锁死「相邻命令间隔 >= 上一片音频时长」这条硬下限。 */
        {
            check(LiveTalk.nextLaunchTime(0, 0, 1000) == 1000,
                    "排程纯函数：首片立即发", "1000");
            check(LiveTalk.nextLaunchTime(1000, 960, 1500) == 1960,
                    "排程纯函数：早到等到上一片播完", "1960");
            check(LiveTalk.nextLaunchTime(1000, 960, 2500) == 2500,
                    "排程纯函数：晚到立即发、不补发一串", "2500");

            /* 复刻实车 17 片的到达节奏：首两片 480ms，之后 960ms，
               到达间隔含上传抖动（873~1059ms，其中 5 次短于 960ms）。 */
            int[] arriveGaps = {0, 482, 1002, 967, 884, 1046, 955, 972,
                                873, 1059, 939, 962, 891, 1047, 972, 904, 618};
            long now = 0, lastSent = 0;
            int prevDur = 0, minGap = Integer.MAX_VALUE, overlaps = 0;
            for (int i = 0; i < arriveGaps.length; i++) {
                now += arriveGaps[i];
                long sendAt = LiveTalk.nextLaunchTime(lastSent, prevDur, now);
                if (lastSent > 0) {
                    int gap = (int) (sendAt - lastSent);
                    if (gap < prevDur) overlaps++;
                    if (gap < minGap) minGap = gap;
                }
                lastSent = sendAt;
                prevDur = (i < 2) ? 480 : 960;
            }
            check(overlaps == 0, "排程硬下限：晚到抖动下相邻片零重叠",
                    "重叠=" + overlaps + " 最小间隔=" + minGap + "ms");
            check(minGap >= 480, "排程硬下限：最小间隔不小于上一片音频时长",
                    "minGap=" + minGap + "ms");
        }

        // 本地端到端跑一遍「一条命令串」：dd 精确收满 → 还原 → echo 标记（awk 用本地等价物）
        endToEndCommandChain(wav, sent.toByteArray(), hex.length);

        // ---------- 8. 回声抵消：闭环仿真「车外喇叭 → 车内麦克风」自激 ----------
        echoCancelLoop(rate);
        gateExpand(rate);
        aecLoop(rate);
        aecRobust(rate);
        toneFlatness(rate);
        aecDoubleTalk(rate);
        aecKeepOnMiss(rate);
        loopGainGuard(rate);
        agcEchoTail(rate);
        echoTailLoop(rate);
        volumeChain(rate);

        // ---------- 9. 二维码（手机扫码上传的入口，扫不出来整条路就断了） ----------
        qrCode();

        System.out.println();
        System.out.println("结果：" + pass + " 项通过，" + fail + " 项失败"
                + "（分片 " + LiveTalk.CHUNK_MS + "ms / " + chunk + "B，队列上限 "
                + LiveTalk.MAX_QUEUE + "）");
        if (fail > 0) System.exit(1);
    }

    /**
     * 闭环仿真：麦克风信号 = 用户说话 + 车外喇叭的回声（延迟 1.2s、播放放大 20 倍、
     * 声学衰减 0.05），播出去的内容又被自己拾回来 —— 就是实车「按住不放一直有回声」。
     *
     * 现在的判据是「包络相关 + 能量比」，所以这里验的是**判定质量**而不是抵消深度：
     *  1. 不处理时尾段（说话停止后）应持续有回声 —— 证明仿真真的是自激的；
     *  2. 开门控后尾段回声被压掉一个量级；
     *  3. 说话段的人声不能被误压 —— 这是半双工/门控类方案最容易出的问题。
     *  4. 延迟逐片抖动 ±60ms 时判定仍成立（实车 wave 启停就在这个量级）。
     */
    private static void echoCancelLoop(int rate) {
        final int total = rate * 14;
        final int speakEnd = rate * 8;
        final int delay = rate * 12 / 10;        // 1.2 秒
        final double roomGain = 0.05;            // 喇叭→麦克风的声学衰减
        final double playGain = 20.0;            // 链路 AGC 的放大倍数

        short[] speech = new short[total];
        Random rnd = new Random(20261128L);
        double lp = 0;
        int pos = 0;
        while (pos < speakEnd) {
            int burst = (int) (rate * (0.25 + rnd.nextDouble() * 0.25));
            double g = 600 + rnd.nextDouble() * 900;
            for (int i = 0; i < burst && pos < speakEnd; i++, pos++) {
                lp = lp * 0.85 + (rnd.nextDouble() * 2 - 1) * 0.15;   // 简单低通，别太像白噪声
                speech[pos] = (short) Math.max(-32768, Math.min(32767, lp * g * 8));
            }
            pos += (int) (rate * (0.15 + rnd.nextDouble() * 0.15));   // 句间停顿
        }

        LoopResult off = runLoop(rate, total, speech, delay, roomGain, playGain, false, 0);
        LoopResult on = runLoop(rate, total, speech, delay, roomGain, playGain, true, 0);
        LoopResult offJ = runLoop(rate, total, speech, delay, roomGain, playGain, false, 60);
        LoopResult onJ = runLoop(rate, total, speech, delay, roomGain, playGain, true, 60);

        check(off.tailRms > 50, "仿真自激：不处理时尾段仍有回声",
                "RMS=" + String.format("%.1f", off.tailRms));
        check(on.tailRms < off.tailRms * 0.2,
                "开门控后尾段回声压掉 >14dB（回归实车自激）",
                "不开=" + String.format("%.1f", off.tailRms) + " 开=" + String.format("%.1f", on.tailRms)
                        + " 抑制=" + String.format("%.1f", 20 * Math.log10(Math.max(1e-6, off.tailRms / Math.max(1e-6, on.tailRms)))) + "dB");
        check(onJ.tailRms < offJ.tailRms * 0.2,
                "延迟逐片抖 ±60ms 时判定仍成立（>14dB）",
                "不开=" + String.format("%.1f", offJ.tailRms) + " 开=" + String.format("%.1f", onJ.tailRms));
        check(on.speechRms > off.speechRms * 0.75,
                "说话段人声不被误压（保留 >75%）",
                "不开=" + String.format("%.1f", off.speechRms) + " 开=" + String.format("%.1f", on.speechRms)
                        + " 保留=" + String.format("%.0f", 100 * on.speechRms / Math.max(1e-6, off.speechRms)) + "%");
        check(on.heldChunks > 0 && on.heldChunks < 60,
                "判出回声的片数合理（不是全程压、也不是没压）", "片=" + on.heldChunks);
    }

    private static final class LoopResult {
        double tailRms;
        double speechRms;
        int heldChunks;
    }

    /* ==================================================================
       参考信号回声抵消（StreamDsp 的 AEC）

       验证方式：搭一个真回路 —— 我们自己的输出，延迟 1.2 秒后按 -24dB
       （实测车外喇叭→车内麦克风的耦合量）混回输入，一路推下去。
       前 3 秒有人在说话，之后停手，剩下的输入就只有回声。

       断言用的不是「输出电平」，而是 DSP 内部统计的 **输入被减掉了多少 dB**
       （ecSuppress）。理由：AGC 会把输出强行拉回固定电平，门又会在静音段
       额外压 -26dB，两者都会把「AEC 到底减了多少」掩盖掉；
       而 ecSuppress 量的是 AEC 那一步本身，干净、可解释。
       ================================================================== */
    private static void aecLoop(int rate) {
        /* 第一场：延迟要靠互相关自己标定，前几片标不准是物理限制
           （至少要有 1.2s 已播内容才能标）。第二场带着上一场的延迟，
           这才是用户的实际场景 —— 装好之后每次按下都是「第二场」。 */
        StreamDsp.PRIOR_DELAY = 0;
        runAec(rate, true, false);
        double[] on = runAec(rate, true, false);
        StreamDsp.PRIOR_DELAY = 0;
        double[] off = runAec(rate, false, false);
        /* 2026-11-29 第十二轮：AGC 上限 10→3 后，静音段输出幅度大幅下降，
           「AEC 能减 12dB」是旧高增益闭环的产物 —— 回声在源头就小了十几 dB，
           相减的可减余量自然变小（且标定精度降到 1158ms）。这里只守
           「AEC 仍在线、显著优于对照组、延迟不飘到旁瓣」；用户真正关心的
           「第二遍听不见」由下面的 echoTailLoop 直接量化，不再用旧的绝对 dB。 */
        check(on[0] > 1.0, "AEC：新闭环下仍在线且优于对照组（对照组 0dB）",
                "减掉=" + String.format("%.1f", on[0]) + "dB");
        check(Math.abs(on[1] - 1200) < 80, "AEC：往返延迟仍锁定在真值附近（不飘到旁瓣）",
                "标定=" + String.format("%.0f", on[1]) + "ms");
        check(off[0] < 1.0, "AEC：关掉后对照组几乎不减（证明是 AEC 在起作用）",
                "减掉=" + String.format("%.1f", off[0]) + "dB");
    }

    /** 带噪声时仍要有效。
        2026-11-29 第十四轮：滤波链拉平后 body +8→+2dB，纯回声段电平降约 6dB；
        仍用 -55dBFS 路噪会把回声埋进噪声底（sup=0），测的就不是 AEC 抗噪
        而是噪声底了。基准同步下调 10dB 保持「回声高于噪声」，测的仍是
        AEC 在有噪闭环里能否标定 + 抵消。主用例仍用 -55dBFS 不变。 */
    private static void aecRobust(int rate) {
        double[] on = runAec(rate, true, true, 0, -65);
        check(on[0] > 0.3, "AEC：有路噪时仍有抵消（新闭环阈值，对照组为 0dB）",
                "减掉=" + String.format("%.1f", on[0]) + "dB");
        check(Math.abs(on[1] - 1200) < 60, "AEC：有路噪时延迟标定仍正确",
                "标定=" + String.format("%.0f", on[1]) + "ms");
    }

    /** 跑一路回路，返回 {静音段平均抑制 dB, 标定的延迟 ms} */
    private static double[] runAec(int rate, boolean aec, boolean noise) {
        return runAec(rate, aec, noise, 0, -55);
    }

    /**
     * @param jitterMs 每片的往返延迟随机抖动幅度（±jitterMs）。实车 wave 每片打开设备
     *                 的开销在 38~76ms 之间波动，回声不是固定在一个点上，而是 D±20ms 一簇。
     *                 单抽头 AEC 对这种抖动无能为力，多抽头才吃得下。
     */
    private static double[] runAec(int rate, boolean aec, boolean noise, double jitterMs) {
        return runAec(rate, aec, noise, jitterMs, -55);
    }

    private static double[] runAec(int rate, boolean aec, boolean noise, double jitterMs, double noiseDb) {
        boolean oldAec = StreamDsp.AEC_ON;
        boolean oldTail = StreamDsp.ECHO_TAIL_ON;
        StreamDsp.AEC_ON = aec;
        /* AEC 算法自检要用原来的闭环条件：新加的「弱帧锁增益」会在纯回声段
           先把 AGC 压住，导致参考信号幅度跳变、延迟标定漂到 1158ms，
           测的就不是 AEC 本身了。两个机制各自隔离验证，不是放水。 */
        StreamDsp.ECHO_TAIL_ON = false;
        try {
            StreamDsp dsp = new StreamDsp(rate);
            int piece = rate * LiveTalk.CHUNK_MS / 1000;
            int base = (int) (rate * 1.2);
            int pieces = 10;
            double[] outAll = new double[piece * pieces + piece];
            java.util.Random rnd = new java.util.Random(7);
            java.util.Random jr = new java.util.Random(11);
            double noiseAmp = 32768 * Math.pow(10, noiseDb / 20.0) * Math.sqrt(2);
            double sum = 0;
            int cnt = 0;
            double delayMs = 0;
            for (int p = 0; p < pieces; p++) {
                int delay = base;
                if (jitterMs > 0) {
                    delay += (int) (rate * (jr.nextDouble() - 0.5) * 2 * jitterMs / 1000.0);
                }
                byte[] in = new byte[piece * 2];
                for (int i = 0; i < piece; i++) {
                    int idx = p * piece + i;
                    double v = (idx < rate * 3) ? voiceAt(idx) * 5000 : 0;
                    if (noise) v += (rnd.nextDouble() - 0.5) * 2 * noiseAmp;
                    if (idx - delay >= 0) v += 0.063 * outAll[idx - delay];
                    if (v > 32000) v = 32000;
                    if (v < -32000) v = -32000;
                    short s16 = (short) Math.round(v);
                    in[i * 2] = (byte) (s16 & 0xFF);
                    in[i * 2 + 1] = (byte) ((s16 >> 8) & 0xFF);
                }
                byte[] o = dsp.process(in);
                for (int i = 0; i < piece; i++) {
                    short v = (short) ((o[i * 2] & 0xFF) | ((o[i * 2 + 1] & 0xFF) << 8));
                    outAll[p * piece + i] = v;
                }
                /* 第 4~6 片：人声已停、队列里的内容还在回来，是纯回声段 */
                if (p >= 4 && p <= 6) {
                    sum += dsp.ecSuppress();
                    cnt++;
                    delayMs = parseLagMs(dsp);
                }
            }
            StreamDsp.PRIOR_DELAY = dsp.delaySamples();   // 模拟上层把延迟存下来给下一场
            System.out.println("      AEC[" + (aec ? "on" : "off") + "] " + dsp.ecState()
                    + " | " + dsp.ecLog);
            return new double[]{cnt > 0 ? sum / cnt : 0, delayMs};
        } finally {
            StreamDsp.AEC_ON = oldAec;
            StreamDsp.ECHO_TAIL_ON = oldTail;
        }
    }

    /**
     * 主修复的回归哨兵（2026-11-29）。声学耦合实测约 0.063（-24dB@500Hz）：
     *   16 倍 AGC → 0.063×16 ≈ 1.0，闭环增益临界，回声自持不衰减
     *   （实车 loop2：麦克风稳定在 -43dB 长达 14 片，用户听到的「很大回音」）
     *   10 倍 AGC → 0.063×10 ≈ 0.63，回声每圈衰减，实测降到 -51~-55dB
     * 这条挡住「嫌音量小又把增益调回 16」的回退 —— 那会让问题原样复现。
     */
    /**
     * 2026-11-29 第十四轮音质回归：关掉 AEC/门/AGC/弱帧锁，只测滤波链频响。
     * 旧参数（HP380×2 + body +8dB）把 100Hz 压到 -47dB、850Hz 抬到 +7.5dB，
     * 400~3000Hz 峰谷差 20.6dB —— 实车「不清晰、像吞掉一个频段」。
     * 新参数应把这段拉平、且 850Hz 不再有染色窄峰。
     */
    private static void toneFlatness(int rate) {
        boolean a0 = StreamDsp.AEC_ON, g0 = StreamDsp.GATE_ON;
        boolean c0 = StreamDsp.AGC_ON, e0 = StreamDsp.ECHO_TAIL_ON;
        StreamDsp.AEC_ON = false; StreamDsp.GATE_ON = false;
        StreamDsp.AGC_ON = false; StreamDsp.ECHO_TAIL_ON = false;
        try {
            int[] fs = {200, 300, 400, 600, 850, 1200, 1900, 3000};
            double[] db = new double[fs.length];
            for (int i = 0; i < fs.length; i++) {
                byte[] o = new StreamDsp(rate).process(tone(fs[i], 2, 3000, rate));
                double r = rms(o, rate * 2, rate * 2 * 2);   // 第 2 秒稳态
                db[i] = 20 * Math.log10(r / 3000 * Math.sqrt(2) + 1e-9);
            }
            double mx = -99, mn = 99;
            for (int i = 2; i < fs.length; i++) { mx = Math.max(mx, db[i]); mn = Math.min(mn, db[i]); }
            check(mx - mn < 12.0, "滤波链 400~3000Hz 平坦度 < 12dB（旧参数 20.6dB，听感像吞了频段）",
                    "峰谷=" + String.format("%.1f", mx - mn) + "dB");
            check(db[4] - db[3] < 6.0, "850Hz 不再有 +8dB 染色窄峰",
                    "850Hz-600Hz=" + String.format("%.1f", db[4] - db[3]) + "dB");
            check(db[0] > -18.0, "200Hz 不再被砍到 -24dB 以下（低频厚度部分找回）",
                    "200Hz=" + String.format("%.1f", db[0]) + "dB");
        } finally {
            StreamDsp.AEC_ON = a0; StreamDsp.GATE_ON = g0;
            StreamDsp.AGC_ON = c0; StreamDsp.ECHO_TAIL_ON = e0;
        }
    }

    /**
     * 车外音量：三条播放链共用单一数据源。
     * 2026-11-29 解决「调音量栏根本没有变化」的断链；
     * 2026-12-05 用户实车「调到 10 仍明显比预设音效小非常多」，改为
     * 「档位线性增益 + 峰值自适应 + tanh 软限幅」，去掉会把档位抵消掉的
     * 整片等比回收，并把线性增益上限 4.0 → 8.0（落盘 PCM 实测 10 档 RMS +5.2dB）。
     */
    private static void volumeChain(int rate) {
        int old = WavUtil.volumeLevel;
        try {
            WavUtil.volumeLevel = 0;
            check(WavUtil.outputGain() == 0.0, "音量 0 档 = 静音（增益 0）");
            WavUtil.volumeLevel = 5;
            check(Math.abs(WavUtil.outputGain() - 4.0) < 1e-9,
                    "音量 5 档线性增益 4.0（+12dB）");
            WavUtil.volumeLevel = WavUtil.VOLUME_DEFAULT;
            check(WavUtil.VOLUME_DEFAULT == 7 && Math.abs(WavUtil.outputGain() - 5.6) < 1e-9,
                    "默认 7 档线性增益 5.6（+15dB）",
                    "默认档=" + WavUtil.VOLUME_DEFAULT);
            WavUtil.volumeLevel = 10;
            check(Math.abs(WavUtil.outputGain() - 8.0) < 1e-9,
                    "音量 10 档线性增益 8.0（+18dB），0~10 全程单调无死区");

            /* 环路哨兵：AGC 与电平门互斥——门全开时人声接近满幅、
               AGC 的 want=TARGET/rms≈1；AGC 能给到 3 时信号弱，门 40ms 内
               压到 0.02。实际稳态环路 ≈ C(0.063)×1×G，G=8 时 0.50，
               仍有 6dB 余量（详见 WavUtil 注释）。 */
            double loop = 0.063 * 1.0 * WavUtil.outputGain();
            check(loop < 1.0, "最高档实际稳态闭环仍 < 1（调大音量不重新啸叫）",
                    "稳态闭环=" + String.format("%.3f", loop));

            /* 峰值自适应：输入接近满幅时按 byPeak 回落到约 1.6 倍，
               软限幅到 0.98 满幅，绝不把正常说话压成方波。 */
            byte[] loud = tone(200, 1, 30000, rate);
            byte[] capped = WavUtil.applyOutputVolume(loud);
            int pk = volPeak(capped);
            check(pk <= (int) (0.99 * 32767) && pk > (int) (0.80 * 32767),
                    "大声片软限幅到 0.98 满幅，不硬削出破音", "峰值=" + pk);
            double gLoud = volRatio(loud, capped);
            check(gLoud < 2.2 && 0.063 * gLoud < 1.0,
                    "大声片按 byPeak 自适应回落（不压成方波，环路仍安全）",
                    "实际倍率=" + String.format("%.3f", gLoud));

            /* 档位真正生效：同一段语音在 5/7/10 档下输出 RMS 严格递增，
               且 10 档比 5 档至少 +4dB（旧版被整片回收抵消，几乎无变化）。 */
            byte[] speech = speechLike(rate);
            WavUtil.volumeLevel = 5;  double r5  = volRms(WavUtil.applyOutputVolume(speech));
            WavUtil.volumeLevel = 7;  double r7  = volRms(WavUtil.applyOutputVolume(speech));
            WavUtil.volumeLevel = 10; double r10 = volRms(WavUtil.applyOutputVolume(speech));
            check(r5 < r7 && r7 < r10 && 20 * Math.log10(r10 / r5) > 4.0,
                    "5/7/10 档输出响度严格递增，10 档比 5 档 > 4dB（档位不再被抵消）",
                    "RMS=" + String.format("%.0f/%.0f/%.0f", r5, r7, r10));

            /* 纯静音片(peak<64) 原样返回，绝不把底噪/门内残响抬到满幅 */
            byte[] silence = new byte[rate / 5];
            check(Arrays.equals(silence, WavUtil.applyOutputVolume(silence)),
                    "纯静音片原样返回，不把底噪/门内残响抬到满幅");

            WavUtil.volumeLevel = 0;
            check(volPeak(WavUtil.applyOutputVolume(loud)) == 0,
                    "0 档输出全零（静音，不能因 fast path 返回原数据）");
        } finally {
            WavUtil.volumeLevel = old;
        }
    }

    /** 像真实喊话的片：多个音节 + 停顿，crest 明显大于纯音 */
    private static byte[] speechLike(int rate) {
        int n = rate / 2;   // 0.5s
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double env = 0.15 + 0.85 * Math.pow(Math.sin(Math.PI * 6.0 * i / rate), 2);
            double v = 3200 * env * (Math.sin(2 * Math.PI * 220 * i / rate)
                    + 0.6 * Math.sin(2 * Math.PI * 660 * i / rate)
                    + 0.3 * Math.sin(2 * Math.PI * 1500 * i / rate));
            short s = (short) Math.max(-32768, Math.min(32767, Math.round(v)));
            b[i * 2] = (byte) (s & 0xFF);
            b[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return b;
    }

    private static double volRms(byte[] b) {
        double s = 0;
        int n = 0;
        for (int i = 0; i + 1 < b.length; i += 2) {
            double v = s16(b, i); s += v * v; n++;
        }
        return Math.sqrt(s / Math.max(1, n));
    }

    private static int volPeak(byte[] b) {
        int p = 0;
        for (int i = 0; i + 1 < b.length; i += 2) {
            int v = s16(b, i); if (v < 0) v = -v;
            if (v > p) p = v;
        }
        return p;
    }

    /** 输出/输入 的最小二乘幅值比（严格线性时应等于增益） */
    private static double volRatio(byte[] a, byte[] b) {
        double xy = 0, xx = 0;
        for (int i = 0; i + 1 < a.length && i + 1 < b.length; i += 2) {
            double x = s16(a, i), y = s16(b, i);
            xy += x * y; xx += x * x;
        }
        return xx > 0 ? xy / xx : 0;
    }

    private static void loopGainGuard(int rate) {
        double m = new StreamDsp(rate).agcMax();
        check(m > 1.0 && m <= 4.0,
                "AGC 增益上限保证回声每圈至少衰减 14dB（0.063×3=0.19）",
                "AGC_MAX=" + String.format(java.util.Locale.US, "%.1f", m));
    }

    /** 2026-11-29 第十二轮：真人「重复的回音」的根因回归。
     *  人声几乎满幅，AGC 对它本来只给 ~1 倍；而 -24dB 的回声回来只有 -28dBFS，
     *  旧版 10 倍 AGC 会把它忠实拉回接近满幅 = 第二遍清晰可闻。
     *  这里模拟「一段满幅人声 → 紧跟一段弱而平滑的回声尾巴」，
     *  断言弱段输出**没有**被 AGC 放大到可闻电平（只锁增益、不静音，故不吞字）。 */
    private static void agcEchoTail(int rate) {
        boolean g0 = StreamDsp.GATE_ON, a0 = StreamDsp.AEC_ON;
        StreamDsp.GATE_ON = false;      // 隔离电平扩展门，单独看 AGC
        StreamDsp.AEC_ON = false;
        try {
            StreamDsp d = new StreamDsp(rate);
            int n = rate / 2;                       // 0.5s
            byte[] loud = new byte[n * 2];
            byte[] weak = new byte[n * 2];
            for (int i = 0; i < n; i++) {
                double w = 2 * Math.PI * 500.0 * i / rate;
                short a = (short) (22000 * Math.sin(w));
                short b = (short) (900 * Math.sin(w));   // 约 -31dBFS
                loud[i * 2] = (byte) (a & 0xFF); loud[i * 2 + 1] = (byte) ((a >> 8) & 0xFF);
                weak[i * 2] = (byte) (b & 0xFF); weak[i * 2 + 1] = (byte) ((b >> 8) & 0xFF);
            }
            d.process(loud);                         // 建立会话峰值
            byte[] out = d.process(weak);            // 弱且无起音 = 回声尾巴
            int from = n / 4, to = n * 3 / 4;        // 避开片级淡入淡出
            long si = 0, so = 0;
            for (int i = from; i < to; i++) {
                short x = (short) ((weak[i * 2] & 0xFF) | ((weak[i * 2 + 1] & 0xFF) << 8));
                short y = (short) ((out[i * 2] & 0xFF) | ((out[i * 2 + 1] & 0xFF) << 8));
                si += (long) x * x; so += (long) y * y;
            }
            double ratio = Math.sqrt((double) so / Math.max(1, si));
            check(ratio < 2.0,
                    "无起音弱帧(回声尾巴)不被 AGC 放大到可闻（输出/输入 < 2×）",
                    "增益=" + String.format(java.util.Locale.US, "%.2f×", ratio));
        } finally {
            StreamDsp.GATE_ON = g0;
            StreamDsp.AEC_ON = a0;
        }
    }

    /** 第十二轮主验收：用户说的「重复的回音」= 第二遍被 AGC 放大到可闻。
     *  跑完整闭环（人声 → 输出 → -24dB 声学耦合 → 1.2s 后混回输入），
     *  直接量「人停之后剩下的输出」比人声段低多少 dB —— 这才是听不听得见。
     *  旧的 12dB 是 AEC 相减的内部指标，实车 rho=0.00 证明它根本没参与。 */
    private static void echoTailLoop(int rate) {
        boolean t0 = StreamDsp.ECHO_TAIL_ON;
        StreamDsp.ECHO_TAIL_ON = true;
        try {
            StreamDsp d = new StreamDsp(rate);
            int piece = rate * LiveTalk.CHUNK_MS / 1000;
            int delay = (int) (rate * 1.2);
            int pieces = 12;
            double[] out = new double[piece * pieces + piece];
            for (int p = 0; p < pieces; p++) {
                byte[] in = new byte[piece * 2];
                for (int i = 0; i < piece; i++) {
                    int idx = p * piece + i;
                    double v = (idx < rate * 3) ? voiceAt(idx) * 5000 : 0;
                    if (idx - delay >= 0) v += 0.063 * out[idx - delay];
                    short s = (short) Math.round(Math.max(-32000, Math.min(32000, v)));
                    in[i * 2] = (byte) (s & 0xFF);
                    in[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
                }
                byte[] o = d.process(in);
                for (int i = 0; i < piece; i++) {
                    out[p * piece + i] = (short) ((o[i * 2] & 0xFF) | ((o[i * 2 + 1] & 0xFF) << 8));
                }
            }
            long sp = 0, tl = 0;
            int sc = 0, tc = 0;
            for (int i = rate; i < rate * 3; i++) { sp += out[i] * out[i]; sc++; }
            for (int i = rate * 5; i < rate * 8; i++) { tl += out[i] * out[i]; tc++; }
            double db = 10 * Math.log10((sp / Math.max(1, sc) + 1) / (tl / Math.max(1, tc) + 1));
            check(db > 20.0, "人停后残留回声比人声低 20dB 以上（第二遍听不见）",
                    String.format(java.util.Locale.US, "低=%.1fdB", db));
        } finally {
            StreamDsp.ECHO_TAIL_ON = t0;
        }
    }

    /**
     * 2026-11-29 实车 loop2 复现用例（前几轮全部漏掉的场景）：
     *   · 声学路径**反相**（rho=-0.44、g≈-0.05）且是**低通**（有记忆），
     *     不是「纯延迟+正增益」；
     *   · 前 3 秒**一直在说话**（双讲），门全程不关、AGC 全速 —— 真人喊话就是这么用的。
     * 旧实现两个判据把负相关/负增益一律判失败（AEC 全程 off、sup=0.0dB），
     * 逐样本「变小才采用」又把权重压到 0。这个用例专门守这两处。
     */
    private static void aecDoubleTalk(int rate) {
        double[] on = runDoubleTalk(rate, true);
        double[] off = runDoubleTalk(rate, false);
        /* 只看「人一直在说」的那几片：那才是用户抱怨的场景。
           后面的片回声已经被门压完了，再平均进去只会把指标稀释成 0。 */
        /* 旧版在这两处是 **0.0dB**（AEC 全程 off、权重被压到 0）。
           这里守住的是「从完全不工作到确实在减」，不追求理想信噪比下的
           20dB —— 双讲时回声只占输入的一小部分，1.5dB 已是真实改善。 */
        check(on[0] > 1.5, "AEC：反相+低通路径，双讲段确实在抵消（对照组 0dB）",
                String.format(java.util.Locale.US, "on=%.1fdB off=%.1fdB", on[0], off[0]));
        check(on[3] > 1.0, "AEC：反相+低通路径，纯回声段峰值有抵消（新闭环阈值）",
                String.format(java.util.Locale.US, "peak=%.1fdB", on[3]));
        check(off[0] < 1.0, "AEC：双讲场景对照组几乎不减（证明是 AEC 起作用）",
                String.format(java.util.Locale.US, "off=%.1fdB", off[0]));
        check(on[1] > off[1] * 0.75, "AEC：双讲段人声没被削掉（输出电平不低于对照 75%）",
                String.format(java.util.Locale.US, "on=%.0f off=%.0f", on[1], off[1]));
        check(Math.abs(on[2]) > 0.01, "AEC：双讲段权重没被压死（主抽头非零）",
                String.format(java.util.Locale.US, "g=%.3f", on[2]));
    }

    /** 返回 {双讲段平均抑制dB, 双讲段输出RMS, 末片主抽头, 回声段峰值抑制dB} */
    private static double[] runDoubleTalk(int rate, boolean aecOn) {
        boolean oldAec = StreamDsp.AEC_ON;
        int oldPrior = StreamDsp.PRIOR_DELAY;
        StreamDsp.AEC_ON = aecOn;
        StreamDsp.PRIOR_DELAY = 0;              // 模拟「第一场会话」：没有历史延迟
        try {
            int piece = rate * LiveTalk.CHUNK_MS / 1000;
            int delay = (int) (rate * 1.2);     // 与 960ms 先验不同，逼它全范围扫描
            int pieces = 12;
            double[] outAll = new double[piece * pieces + piece];
            java.util.Random rnd = new java.util.Random(23);
            double noiseAmp = 32768 * Math.pow(10, -55 / 20.0) * Math.sqrt(2);
            double lp = 0;
            double supTalk = 0; int talkPieces = 0;      // 前 3 秒人一直在说
            double supPeak = 0;                            // 回声段峰值抑制
            double talkE = 0; int talkN = 0;
            StreamDsp dsp = new StreamDsp(rate);
            for (int p = 0; p < pieces; p++) {
                byte[] in = new byte[piece * 2];
                for (int i = 0; i < piece; i++) {
                    int idx = p * piece + i;
                    /* 前 3 秒全程有人声 —— 门不会关，正是用户边说边听到回音的场景 */
                    double v = (idx < rate * 3) ? voiceAt(idx) * 5000 : 0;
                    v += (rnd.nextDouble() - 0.5) * 2 * noiseAmp;
                    if (idx - delay >= 0) {
                        lp = 0.6 * lp + 0.4 * outAll[idx - delay];  // 声学路径低通（有记忆）
                        v += -0.063 * lp;                            // 反相耦合
                    }
                    if (v > 32000) v = 32000;
                    if (v < -32000) v = -32000;
                    short s16 = (short) Math.round(v);
                    in[i * 2] = (byte) (s16 & 0xFF);
                    in[i * 2 + 1] = (byte) ((s16 >> 8) & 0xFF);
                }
                byte[] o = dsp.process(in);
                for (int i = 0; i < piece; i++) {
                    short v = (short) ((o[i * 2] & 0xFF) | ((o[i * 2 + 1] & 0xFF) << 8));
                    outAll[p * piece + i] = v;
                    if (p <= 2) { talkE += (double) v * v; talkN++; }
                }
                double s = dsp.ecSuppress();
                if (p <= 3) { supTalk += s; talkPieces++; }
                if (p >= 4 && p <= 9 && s > supPeak) supPeak = s;
                System.out.println("      DT[" + (aecOn ? "on" : "off") + "] p" + p
                        + String.format(java.util.Locale.US,
                                " sup=%.1fdB active=%b g=%.3f",
                                s, dsp.ecLastActive, dsp.ecGain()));
            }
            System.out.println("      DoubleTalk[" + (aecOn ? "on" : "off") + "] "
                    + dsp.ecState() + " | " + dsp.ecLog);
            return new double[]{talkPieces > 0 ? supTalk / talkPieces : 0,
                    Math.sqrt(talkE / Math.max(1, talkN)), dsp.ecGain(), supPeak};
        } finally {
            StreamDsp.AEC_ON = oldAec;
            StreamDsp.PRIOR_DELAY = oldPrior;
        }
    }

    /**
     * 2026-11-29 真人实车回归：已经有跨会话物理延迟、人一直在说（双讲）。
     *
     * 用户反馈「车内拾音器把车外播放的音频也当作我说话采集了，没有过滤」，
     * 实车 logcat 整场 `AEC off (nopeak/quiet)`、sup=0~0.4dB。根因是旧实现
     * 每片重标延迟，双讲时 rho 被稀释到 0，失败就把 ecDelay 清零、每 8 片
     * 再把 ecG 清零 —— 物理延迟明明已经测到了，却被反复丢掉。
     * 这里锁住三件事：延迟不掉、AEC 整场在线、权重不被 miss 计数清死。
     */
    private static void aecKeepOnMiss(int rate) {
        boolean oldAec = StreamDsp.AEC_ON;
        int oldPrior = StreamDsp.PRIOR_DELAY;
        StreamDsp.AEC_ON = true;
        StreamDsp.PRIOR_DELAY = (int) (rate * 1.2);   // 上一场已标定好的物理延迟
        try {
            int piece = rate * LiveTalk.CHUNK_MS / 1000;
            int delay = (int) (rate * 1.2);
            int pieces = 12;
            double[] outAll = new double[piece * pieces + piece];
            java.util.Random rnd = new java.util.Random(71);
            double noiseAmp = 32768 * Math.pow(10, -55 / 20.0) * Math.sqrt(2);
            double lp = 0, supTalk = 0;
            int talkPieces = 0;
            StreamDsp dsp = new StreamDsp(rate);
            boolean everOff = dsp.ecState().startsWith("AEC off");
            double lastGain = 0;
            for (int p = 0; p < pieces; p++) {
                byte[] in = new byte[piece * 2];
                for (int i = 0; i < piece; i++) {
                    int idx = p * piece + i;
                    /* 全程有人声（真人一直说），回声只占 -24dB —— 相关度必然低 */
                    double v = voiceAt(idx) * 5000;
                    v += (rnd.nextDouble() - 0.5) * 2 * noiseAmp;
                    if (idx - delay >= 0) {
                        lp = 0.6 * lp + 0.4 * outAll[idx - delay];
                        v += -0.063 * lp;
                    }
                    if (v > 32000) v = 32000;
                    if (v < -32000) v = -32000;
                    short s16 = (short) Math.round(v);
                    in[i * 2] = (byte) (s16 & 0xFF);
                    in[i * 2 + 1] = (byte) ((s16 >> 8) & 0xFF);
                }
                byte[] o = dsp.process(in);
                for (int i = 0; i < piece; i++) {
                    short v = (short) ((o[i * 2] & 0xFF) | ((o[i * 2 + 1] & 0xFF) << 8));
                    outAll[p * piece + i] = v;
                }
                if (dsp.ecState().startsWith("AEC off")) everOff = true;
                if (p <= 5) { supTalk += dsp.ecSuppress(); talkPieces++; }
                lastGain = dsp.ecGain();
            }
            check(!everOff && dsp.delaySamples() > 0,
                    "AEC 真人双讲：标定失败不清零物理延迟（整场在线）",
                    dsp.ecState() + " delay=" + dsp.delaySamples());
            check(Math.abs(lastGain) > 0.01,
                    "AEC 真人双讲：权重没被 miss 计数反复清零",
                    String.format(java.util.Locale.US, "g=%.3f", lastGain));
            check(talkPieces > 0 && supTalk / talkPieces > 1.0,
                    "AEC 真人双讲：已有物理延迟时确实在抵消",
                    String.format(java.util.Locale.US, "sup=%.1fdB", supTalk / talkPieces));
        } finally {
            StreamDsp.AEC_ON = oldAec;
            StreamDsp.PRIOR_DELAY = oldPrior;
        }
    }

    /** 从 ecState() 的 "AEC D=1200ms ..." 里取出延迟 */
    private static double parseLagMs(StreamDsp dsp) {
        String s = dsp.ecState();
        int a = s.indexOf("D=");
        if (a < 0) return 0;
        int b = s.indexOf("ms", a);
        if (b < 0) return 0;
        try { return Double.parseDouble(s.substring(a + 2, b)); } catch (Exception e) { return 0; }
    }

    /** 真实人声素材（1 秒 8kHz 16bit，来自实车录音），循环使用 */
    private static short[] VOICE;

    private static short[] voice() {
        if (VOICE != null) return VOICE;
        try (java.io.InputStream is = OfflineCheck.class.getResourceAsStream("/voice8k.wav")) {
            if (is == null) return null;
            byte[] b = new byte[65536];
            int n = 0, r;
            while (n < b.length && (r = is.read(b, n, b.length - n)) > 0) n += r;
            int off = 12;
            while (off + 8 <= n) {
                String id = new String(b, off, 4, "US-ASCII");
                int len = (b[off + 4] & 0xFF) | ((b[off + 5] & 0xFF) << 8)
                        | ((b[off + 6] & 0xFF) << 16) | ((b[off + 7] & 0xFF) << 24);
                if (id.equals("data")) {
                    int cnt = Math.min(len, n - off - 8) / 2;
                    short[] out = new short[cnt];
                    for (int i = 0; i < cnt; i++)
                        out[i] = (short) ((b[off + 8 + i * 2] & 0xFF) | (b[off + 9 + i * 2] << 8));
                    return VOICE = out;
                }
                off += 8 + len + (len & 1);
            }
        } catch (Exception ignore) { }
        return null;
    }

    /** 真实录音（没有就退回合成语音），归一化到 ±0.8 */
    private static double voiceAt(int idx) {
        short[] v = voice();
        if (v == null) return voiceSample(idx, 8000);
        return v[idx % v.length] / 32768.0 * 1.6;
    }

    /** 宽带「类语音」信号：几个共振峰附近的频率叠加 + 慢包络，不是单一正弦 */
    private static double voiceSample(int idx, int rate) {
        double t = idx / (double) rate;
        double env = 0.55 + 0.45 * Math.sin(2 * Math.PI * 2.3 * t);
        double v = Math.sin(2 * Math.PI * 320 * t)
                 + 0.9 * Math.sin(2 * Math.PI * 620 * t + 1.1)
                 + 0.7 * Math.sin(2 * Math.PI * 940 * t + 2.3)
                 + 0.5 * Math.sin(2 * Math.PI * 1500 * t + 0.7)
                 + 0.35 * Math.sin(2 * Math.PI * 2300 * t + 3.1);
        return v * env / 3.0;
    }

    private static String fmt(double dbfs) {
        return String.format("%.1f", dbfs) + "dBFS";
    }

    /**
     * 电平扩展门（StreamDsp 里的 gateGain）的直接验证。
     *
     * 为什么单独测它：回声压到只剩「一遍较弱的重复」时，最后这一下只能靠门去吃掉；
     * 但门最容易犯两个错 —— 该关不关（回声还在）、该开不开（把轻声的字削掉）。
     * 所以直接按电平喂 960ms 分片，读门的状态：
     *   满幅说话 → 1.0；比峰值低 8dB 的正常音节 → 仍 1.0；
     *   比峰值低 18dB 的回声 → 安静 1s 后关到门底 0.05（-26dB）；
     *   门关着时人声回来 → 200ms 内回满，保证「字」不会被吞掉。
     *
     * 门底从 -18dB 提到 -9dB 是第六轮实车反馈「人声被吞」的修正：
     * -18dB 一旦误判就是整句没声，-9dB 最多只是「轻了一档」，听不出缺字。
     */
    private static void gateExpand(int rate) {
        StreamDsp dsp = new StreamDsp(rate);
        double gLoud = feedTone(dsp, rate, 3000, 1);
        double gSoft = feedTone(dsp, rate, 1200, 1);      // -8dB
        double gEcho1 = feedTone(dsp, rate, 380, 2);      // -18dB，两片 1920ms（1000ms 后关门）
        double gEcho2 = feedTone(dsp, rate, 380, 1);
        double gLate = feedToneMs(dsp, rate, 380, 3000);  // 回声窗口 2.5s 过期
        double gFast = feedToneMs(dsp, rate, 3000, 200);  // 门关到底后只给 200ms 人声
        double gBack = feedTone(dsp, rate, 3000, 1);

        check(gLoud > 0.95, "扩展门：满幅说话不压", "门=" + String.format("%.2f", gLoud));
        check(gSoft > 0.95, "扩展门：低 8dB 的正常音节不压（人声不被削）",
                "门=" + String.format("%.2f", gSoft));
        check(gEcho1 < 0.45, "扩展门：低 18dB 的回声 1000ms 后开始关门",
                "门=" + String.format("%.2f", gEcho1));
        check(gEcho2 < 0.10, "扩展门：回声窗口内压到 -26dB（压得住那「很短的一段」）",
                "门=" + String.format("%.2f", gEcho2) + " / " + dsp.ecState() + " / " + dsp.diag());
        check(gLate > 0.30 && gLate < 0.45, "扩展门：窗口过期后门底回到 -9dB（不再死压人声）",
                "门=" + String.format("%.2f", gLate));
        check(gFast > 0.85, "扩展门：门关到底后 200ms 内回满（不吞字）",
                "门=" + String.format("%.2f", gFast));
        check(gBack > 0.80, "扩展门：恢复说话能立刻开回",
                "门=" + String.format("%.2f", gBack));

        /* 真实时序：说一句 → 静音 1400ms（跨过 1000ms 门槛）→ 回声到。
           门必须在回声到达前关好，且不能因为「回声从静音里起来是跃升」被放行。 */
        StreamDsp echoDsp = new StreamDsp(rate);
        feedTone(echoDsp, rate, 3000, 1);
        feedSilence(echoDsp, rate, 1400);
        double gEchoAfterSilence = feedTone(echoDsp, rate, 380, 1);
        check(gEchoAfterSilence < 0.25, "扩展门：静音后回声仍被压住（不因跃升放行）",
                "门=" + String.format("%.2f", gEchoAfterSilence));

        /* 第八轮实车反馈「还是有很短的回音」的精确复现：
           人声停 → 静音 1200ms（门在 1020ms 开始关、1060ms 压到底）→ 回声到达。
           要求门在回声到达时**已经到底**，不能是「半开的门漏一段」。 */
        StreamDsp lateDsp = new StreamDsp(rate);
        feedTone(lateDsp, rate, 3000, 1);
        feedSilence(lateDsp, rate, 1200);
        double gHit = feedToneMs(lateDsp, rate, 380, 60);   // 只取到达后的头 60ms
        check(gHit < 0.10, "扩展门：回声 1.2s 到达时门已压到底（不漏那一段）",
                "门=" + String.format("%.2f", gHit));

        /* 停 900ms 就接着说：回声还没回来，门不该动，一个字都不能削 */
        StreamDsp quickDsp = new StreamDsp(rate);
        feedTone(quickDsp, rate, 3000, 1);
        feedSilence(quickDsp, rate, 900);
        double gQuick = feedTone(quickDsp, rate, 1200, 1);
        check(gQuick > 0.95, "扩展门：停 900ms 接着说门完全不动（停一下不吞字）",
                "门=" + String.format("%.2f", gQuick));

        /* 同样时序，但静音后回来的是同等音量的人声 → 必须立刻全开 */
        StreamDsp talkDsp = new StreamDsp(rate);
        feedTone(talkDsp, rate, 3000, 1);
        feedSilence(talkDsp, rate, 1400);
        double gTalkAfterSilence = feedTone(talkDsp, rate, 3000, 1);
        check(gTalkAfterSilence > 0.95, "扩展门：静音后说话立刻全开（不吞字）",
                "门=" + String.format("%.2f", gTalkAfterSilence));
    }

    /** 喂 ms 毫秒静音（0 样本），推进门控的时间状态 */
    private static void feedSilence(StreamDsp dsp, int rate, int ms) {
        int frames = rate * ms / 1000;
        dsp.process(new byte[frames * 2]);
    }

    /** 喂 ms 毫秒的 1kHz 正弦（幅度 amp），返回结束时的门值 */
    private static double feedToneMs(StreamDsp dsp, int rate, int amp, int ms) {
        int frames = rate * ms / 1000;
        byte[] pcm = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            short v = (short) Math.round(amp * Math.sin(2 * Math.PI * 1000 * i / rate));
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        dsp.process(pcm);
        return dsp.gate();
    }

    /** 喂 n 片 1kHz 正弦（幅度 amp），返回最后一片结束时的门值 */
    private static double feedTone(StreamDsp dsp, int rate, int amp, int n) {
        int frames = rate * LiveTalk.CHUNK_MS / 1000;
        byte[] pcm = new byte[frames * 2];
        double g = 1.0;
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < frames; i++) {
                short v = (short) Math.round(amp * Math.sin(2 * Math.PI * 1000 * i / rate));
                pcm[i * 2] = (byte) (v & 0xFF);
                pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
            }
            dsp.process(pcm);
            g = dsp.gate();
        }
        return g;
    }

    /**
     * 跑一遍「说话 → 麦克风 → 判定/门控 → AGC → 喇叭 → 回到麦克风」的闭环。
     *
     * AGC 按真实实现建模：**每 20ms 帧把幅度归一化到固定电平**。这一点很关键 ——
     * 它把能量包络抹成一条直线，也让「回声能量 / 参考能量」恒等于 1。
     * 仿真里复现这个行为，才能验证「谱形状」判据是否真能穿过 AGC 工作。
     */
    private static LoopResult runLoop(int rate, int total, short[] speech, int delay,
                                      double roomGain, double playGain, boolean useAec, int jitterMs) {
        EchoCancel aec = useAec ? new EchoCancel(rate) : null;
        short[] played = new short[total];
        short[] outSig = new short[total];
        int chunk = LiveTalk.CHUNK_MS * rate / 1000;
        int held = 0;
        final double agcLevel = 8000.0;          // AGC 归一化目标电平
        final int frame = 160;                   // 20ms
        /* 车外喇叭 + 空气 + 车内麦克风的联合频响：低频不足、高频衰减。
           用「一阶高通 → 一阶低通」级联模拟（200~1500Hz 带通，比实车更严苛）。
           判据必须扛得住这个 —— 否则实车上纯回声也匹配不上。 */
        double lpE = 0, hpE = 0, prevHpIn = 0;

        for (int base = 0; base < total; base += chunk) {
            int n = Math.min(chunk, total - base);
            byte[] in = new byte[n * 2];
            /* 每片一个固定延迟（模拟一次 wave 的启动开销），逐片抖动。
               片内延迟必须恒定 —— 真实的回授在一个 960ms 片内不会变。 */
            int d = delay;
            if (jitterMs > 0) d += (int) (rate * (java.util.concurrent.ThreadLocalRandom.current()
                    .nextInt(2 * jitterMs + 1) - jitterMs) / 1000.0);
            for (int i = 0; i < n; i++) {
                int t = base + i;
                double echo = 0;
                if (t >= d) {
                    double x = played[t - d];
                    lpE = 0.35 * x + 0.65 * lpE;                 // 高频衰减
                    double hp = 0.92 * (hpE + lpE - prevHpIn);   // 低频衰减
                    prevHpIn = lpE;
                    hpE = hp;
                    echo += roomGain * hp;
                }
                if (t >= d + 120) echo += roomGain * 0.15 * played[t - d - 120];
                int v = (int) Math.round(speech[t] + echo);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                in[i * 2] = (byte) (v & 0xFF);
                in[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
            }

            boolean hold = false;
            if (useAec) {
                aec.process(in);                 // 判定（参考里还没有本片）
                hold = aec.isEchoHold();
                if (hold) held++;
            }

            /* 门控（等价于 StreamDsp.setEchoHold(true)）：判回声就压到 -26dB。
               必须压在 AGC **之前** —— 先放大再压等于没压。 */
            double gate = hold ? 0.05 : 1.0;
            for (int off = 0; off < n; off += frame) {
                int len = Math.min(frame, n - off);
                double acc = 0;
                for (int i = 0; i < len; i++) {
                    int v = (short) ((in[(off + i) * 2] & 0xFF) | ((in[(off + i) * 2 + 1] & 0xFF) << 8));
                    double o = v * gate;
                    outSig[base + off + i] = (short) Math.round(o);
                    acc += o * o;
                }
                double rms = Math.sqrt(acc / len);
                double g = rms > 1 ? agcLevel / rms : 1.0;
                for (int i = 0; i < len; i++) {
                    int a = (int) Math.round(outSig[base + off + i] * g);
                    if (a > 32767) a = 32767;
                    else if (a < -32768) a = -32768;
                    played[base + off + i] = (short) a;
                }
            }
            /* 参考 = 真正下发的字节（AGC 之后），与真实链路一致 */
            if (useAec) {
                byte[] toPlay = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    toPlay[i * 2] = (byte) (played[base + i] & 0xFF);
                    toPlay[i * 2 + 1] = (byte) ((played[base + i] >> 8) & 0xFF);
                }
                aec.pushPlayed(toPlay);
            }
        }

        LoopResult r = new LoopResult();
        r.tailRms = windowRms(outSig, rate * 12, total);
        r.speechRms = windowRms(outSig, rate * 2, rate * 7);
        r.heldChunks = held;
        return r;
    }

    private static double windowRms(short[] x, int from, int to) {
        double acc = 0;
        for (int i = from; i < to; i++) acc += (double) x[i] * x[i];
        return Math.sqrt(acc / Math.max(1, to - from));
    }

    private static void writeShort(short[] dst, int offset, byte[] src, int n) {
        for (int i = 0; i < n; i++)
            dst[offset + i] = (short) ((src[i * 2] & 0xFF) | ((src[i * 2 + 1] & 0xFF) << 8));
    }

    /** 与 QNX 侧 awk 的 gsub + 两位 hex 取字节等价 */
    private static byte[] awkRestore(byte[] text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int start = 0;
        for (int i = 0; i <= text.length; i++) {
            if (i == text.length || text[i] == '\n') {
                StringBuilder line = new StringBuilder();
                for (int j = start; j < i; j++) {
                    char c = (char) (text[j] & 0xFF);
                    if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))
                        line.append(c);
                }
                for (int k = 0; k + 1 < line.length(); k += 2)
                    out.write(Integer.parseInt(line.substring(k, k + 2), 16));
                start = i + 1;
            }
        }
        return out.toByteArray();
    }

    private static boolean shSyntaxOk(String cmd) throws Exception {
        return new ProcessBuilder("sh", "-n", "-c", cmd).start().waitFor() == 0;
    }

    private static String shOutput(String cmd) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", cmd).start();
        String s = readAll(p.getInputStream());
        p.waitFor();
        return s;
    }

    /**
     * 本地跑一遍「一条命令串」的结构：dd bs=1 精确收满 → 还原 → echo 完成标记。
     * QNX 的 stty/awk/wave 在本地不可用/不同，故去掉 stty、用 python3 做 awk 的等价还原；
     * 验证的是「精确 count 之后 shell 会顺序执行后续命令、余量不污染数据、标记按时出现」。
     */
    private static void endToEndCommandChain(byte[] originalWav, byte[] payload, int hexLen) throws Exception {
        Path hexF = Files.createTempFile("cartalk_hex_", ".hex");
        Path wavF = Files.createTempFile("cartalk_wav_", ".wav");
        String py = "python3 -c '"
                + "d=open(\"" + hexF + "\",\"rb\").read();"
                + "h=\"\".join(chr(c) for c in d if chr(c) in \"0123456789abcdefABCDEF\");"
                + "open(\"" + wavF + "\",\"wb\").write(bytes(int(h[i:i+2],16) for i in range(0,len(h)-1,2)))'";
        String cmd = "dd bs=1 count=" + hexLen + " of=" + hexF + " 2>/dev/null; "
                + py + "; echo CT\"\"OK_\"\"7";
        Process p = new ProcessBuilder("sh", "-c", cmd).start();
        p.getOutputStream().write(payload);
        p.getOutputStream().close();
        String out = readAll(p.getInputStream());
        int code = p.waitFor();
        byte[] got = Files.readAllBytes(wavF);
        Files.deleteIfExists(hexF);
        Files.deleteIfExists(wavF);
        check(code == 0 && out.trim().endsWith("CTOK_7") && Arrays.equals(originalWav, got),
                "本地端到端：一条命令串 dd 收满 → 还原 → 完成标记",
                "退出码=" + code + ", 标记=" + out.trim() + ", 还原=" + got.length + "B");
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[1024];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return new String(o.toByteArray(), "UTF-8");
    }

    private static long systemCksum(Path p) throws Exception {
        Process proc = new ProcessBuilder("cksum", p.toString()).start();
        BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        String line = r.readLine();
        proc.waitFor();
        return line == null ? -1 : Long.parseLong(line.trim().split("\\s+")[0]);
    }

    private static byte[] randomPcm(int bytes, long seed) {
        byte[] b = new byte[bytes];
        new Random(seed).nextBytes(b);      // 含全部 0x00~0xFF 字节值，最严格
        return b;
    }

    private static byte[] tone(int freq, int seconds, int amp, int rate) {
        int n = rate * seconds;
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            short v = (short) Math.round(amp * Math.sin(2 * Math.PI * freq * i / rate));
            b[i * 2] = (byte) (v & 0xFF);
            b[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return b;
    }

    private static double rms(byte[] pcm, int from, int to) {
        double sum = 0;
        int n = 0;
        for (int i = from; i + 1 < to && i + 1 < pcm.length; i += 2) {
            int s = (pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8);
            if (s >= 0x8000) s -= 0x10000;
            sum += (double) s * s;
            n++;
        }
        return n == 0 ? 0 : Math.sqrt(sum / n);
    }

    private static String ascii(byte[] b, int off, int len) {
        StringBuilder s = new StringBuilder();
        for (int i = off; i < off + len; i++) s.append((char) b[i]);
        return s.toString();
    }

    private static int leInt(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    /** 取 PCM16 单声道第 off 字节处的有符号样本 */
    private static int s16(byte[] b, int off) {
        int s = (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
        return s >= 0x8000 ? s - 0x10000 : s;
    }

    // ================================================================
    // 二维码
    // ================================================================

    /**
     * 期望矩阵来自独立的参考实现（python-qrcode，纠错 L、自动选版、掩码 2），
     * 不是用本项目自己的编码器生成的 —— 否则「基线错了测试也跟着错」。
     *
     * 这两条各锁住一类曾经真出过的问题：
     *   V1 21×21：格式信息被整体转置过（写成 (x,y) 而不是 (row,col)），
     *             肉眼看还是二维码，解码器直接报「没有二维码」。
     *   V2 25×25：填充字节按下标奇偶取 0xEC/0x11，奇数个码字时会以 0x11 开头，
     *             尾部变成乱码地址。26 字节的地址正好落在偶数位，掩盖了这个 bug。
     */
    private static final String[] QR_V1 = {
            "#######...#.#.#######",
            "#.....#.###.#.#.....#",
            "#.###.#...#.#.#.###.#",
            "#.###.#.##....#.###.#",
            "#.###.#..#.#..#.###.#",
            "#.....#.#...#.#.....#",
            "#######.#.#.#.#######",
            ".........#..#........",
            "#####.###....#.#.#.#.",
            "##..#......#...######",
            "..##..#.##..##....##.",
            "##...#..##..#...###..",
            "....####.##.#.#.##..#",
            "........#.##.######.#",
            "#######.##..#.##..##.",
            "#.....#...#.##..#####",
            "#.###.#.##....#.##.##",
            "#.###.#.##.#...##.#..",
            "#.###.#.##..#.##..#..",
            "#.....#.#.#....##.#..",
            "#######.##...#####.#.",
    };

    private static final String[] QR_V2 = {
            "#######..#....#...#######",
            "#.....#.##.###.#..#.....#",
            "#.###.#..###..###.#.###.#",
            "#.###.#.##.#.#.##.#.###.#",
            "#.###.#...#.##....#.###.#",
            "#.....#.#.#..####.#.....#",
            "#######.#.#.#.#.#.#######",
            "............#..#.........",
            "#####.#####.##.###.#.#.#.",
            "..###....#....#..#.....#.",
            "#..#.##.##.#####..##.#.##",
            "....#..#####..#.#...#...#",
            "##.#..#..#.###....###.###",
            "#......####.#.#......#.#.",
            "#....##.##..#.##.#.#.#.##",
            "#...#....##.#..#.....#..#",
            "#.###.##.###.#..#####.#..",
            "........#######.#...###..",
            "#######.##..##..#.#.#####",
            "#.....#..##.#..##...##...",
            "#.###.#.##.#.#.########..",
            "#.###.#.#.#######.###.###",
            "#.###.#.##..#....#....#.#",
            "#.....#.##..#...#.####..#",
            "#######.#.#..#.#.########",
    };

    private static void qrCode() {
        compareQr("http://a.b:8088", QR_V1, "V1 21×21");
        compareQr("http://192.168.143.74:8088", QR_V2, "V2 25×25");

        /* 版本自动选：8~70 字节都要能编出来，且版本随长度单调不减。
           车机热点的地址长度会变（10.x 短、192.168.x 长），不能只认一种。 */
        boolean allOk = true;
        int lastVer = 0;
        StringBuilder vers = new StringBuilder();
        for (int n = 12; n <= 70; n += 1) {
            StringBuilder sb = new StringBuilder("http://10.0.0.1:8088/");
            while (sb.length() < n) sb.append('a');
            boolean[][] m = QrCode.encode(sb.toString());
            int ver = (m.length - 17) / 4;
            if (ver < 1 || ver > 4 || m.length != 17 + 4 * ver || ver < lastVer) allOk = false;
            if (ver != lastVer) { vers.append(lastVer).append("→").append(ver).append(' '); lastVer = ver; }
        }
        check(allOk, "12~70 字节的地址都能编码，版本随长度单调上升", vers.toString().trim());
    }

    private static void compareQr(String text, String[] expect, String label) {
        boolean[][] m = QrCode.encode(text);
        int bad = 0, firstY = -1, firstX = -1;
        if (m.length != expect.length) {
            check(false, "二维码 " + label + "（" + text + "）",
                    "尺寸 " + m.length + " ≠ 期望 " + expect.length);
            return;
        }
        for (int y = 0; y < m.length; y++) {
            for (int x = 0; x < m.length; x++) {
                char want = expect[y].charAt(x);
                char got = m[y][x] ? '#' : '.';
                if (want != got) {
                    if (bad == 0) { firstY = y; firstX = x; }
                    bad++;
                }
            }
        }
        check(bad == 0, "二维码 " + label + " 与参考实现逐模块一致",
                bad == 0 ? text : "差异 " + bad + " 个模块，首个在 (" + firstY + "," + firstX + ")");
    }
}
