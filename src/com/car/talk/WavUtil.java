package com.car.talk;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * WAV 封装 + 语音增强 DSP（纯自研，通用信号处理原理）。
 *
 * 处理链（对 8kHz 语音）：
 *   1. 去直流
 *   2. 二阶 IIR 高通 120Hz + 二阶 IIR 低通 3800Hz（12dB/oct，比原来的 6dB/oct 陡一倍）
 *   3. 谱减法降噪：按静音段估计噪声谱，逐帧做谱减 + 噪声底限幅（关键！原来的版本完全没有降噪）
 *   4. 分帧 RMS AGC：按短时能量而非全局峰值调节，并有 attack/release 平滑
 *   5. 软限幅：tanh 压缩，避免削波失真
 *
 * 借鉴的是通用语音前端的「环节构成」，不复制任何第三方代码/参数/标识。
 */
public class WavUtil {

    /** 增强档位：0=原始直出 1=温和 2=标准 3=激进降噪 —— 用于对比试听挑最优 */
    public static final int LEVEL_RAW = 0, LEVEL_MILD = 1, LEVEL_STD = 2, LEVEL_AGG = 3;

    /** 把 PCM 16bit 单声道封成标准 44 字节 WAV */
    public static byte[] pcmToWav(byte[] pcm, int sampleRate) {
        int channels = 1, bits = 16;
        int byteRate = sampleRate * channels * bits / 8;
        int blockAlign = channels * bits / 8;
        int dataLen = pcm.length;
        ByteBuffer bb = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN);
        putAscii(bb, "RIFF");
        bb.putInt(36 + dataLen);
        putAscii(bb, "WAVE");
        putAscii(bb, "fmt ");
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) channels);
        bb.putInt(sampleRate);
        bb.putInt(byteRate);
        bb.putShort((short) blockAlign);
        bb.putShort((short) bits);
        putAscii(bb, "data");
        bb.putInt(dataLen);
        bb.put(pcm);
        return bb.array();
    }

    /**
     * 语音增强主入口。
     * @param level 0 原始 / 1 温和 / 2 标准 / 3 激进降噪
     */
    public static byte[] enhance(byte[] pcm, int rate, int level) {
        if (level == LEVEL_RAW) return pcm;
        int n = pcm.length / 2;
        if (n < 64) return pcm;

        double[] x = new double[n];
        for (int i = 0; i < n; i++) {
            int s = (pcm[i * 2] & 0xFF) | ((pcm[i * 2 + 1] & 0xFF) << 8);
            if (s >= 0x8000) s -= 0x10000;
            x[i] = s;
        }

        // 1. 去直流
        double dc = 0;
        for (double v : x) dc += v;
        dc /= n;
        for (int i = 0; i < n; i++) x[i] -= dc;

        // 2. 二阶 IIR 带通（串联高通 + 低通），斜率 12dB/oct
        double fh = (level == LEVEL_MILD) ? 80.0 : 120.0;      // 温和档保留更多低频厚度
        double fl = (level == LEVEL_MILD) ? 4200.0 : 3800.0;
        highpass2(x, rate, fh);
        lowpass2(x, rate, fl);

        // 3. 谱减降噪（温和档跳过，避免损伤音质；标准/激进档启用）
        if (level >= LEVEL_STD) {
            double strength = (level == LEVEL_AGG) ? 1.8 : 1.1;
            spectralSubtract(x, rate, strength);
        }

        // 4. 分帧 RMS AGC（不用全局峰值！）
        double target = 0.22 * 32767;
        if (level == LEVEL_MILD) target = 0.16 * 32767;
        agcRms(x, rate, target, level >= LEVEL_STD);

        // 5. 软限幅（全档位启用，温和档门限更高、压缩更轻）
        softClip(x, (level == LEVEL_MILD) ? 0.95 * 32767 : 0.85 * 32767);

        byte[] out = new byte[pcm.length];
        for (int i = 0; i < n; i++) {
            int v = (int) Math.round(x[i]);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return out;
    }

    /** 兼容旧调用：默认标准档 */
    public static byte[] enhance(byte[] pcm, int rate) {
        return enhance(pcm, rate, LEVEL_STD);
    }

    /** 二阶 Butterworth 高通，就地处理 */
    private static void highpass2(double[] x, double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha, a1 = -2 * cos, a2 = 1 - alpha;
        double b0 = (1 + cos) / 2, b1 = -(1 + cos), b2 = (1 + cos) / 2;
        biquad(x, b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0);
    }

    /** 二阶 Butterworth 低通，就地处理 */
    private static void lowpass2(double[] x, double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha, a1 = -2 * cos, a2 = 1 - alpha;
        double b0 = (1 - cos) / 2, b1 = 1 - cos, b2 = (1 - cos) / 2;
        biquad(x, b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0);
    }

    /** Direct Form II transposed 二阶节 */
    private static void biquad(double[] x, double b0, double b1, double b2, double a1, double a2) {
        double z1 = 0, z2 = 0;
        for (int i = 0; i < x.length; i++) {
            double in = x[i];
            double out = b0 * in + z1;
            z1 = b1 * in - a1 * out + z2;
            z2 = b2 * in - a2 * out;
            x[i] = out;
        }
    }

    /**
     * 谱减降噪（核心改进）：
     * 用能量最低的若干帧估计噪声谱，逐帧 FFT 后按 strength 系数减去噪声幅值，
     * 保留 8% 噪声底避免「音乐噪声」，再做帧间平滑。
     */
    private static void spectralSubtract(double[] x, double rate, double strength) {
        final int N = 256, HOP = 128;
        int frames = (x.length - N) / HOP + 1;
        if (frames < 3) return;

        double[] win = new double[N];
        for (int i = 0; i < N; i++) win[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1));

        // 第一遍：逐帧功率谱，取每个频点的最小值作为噪声估计（更稳，不要求开头静音）
        double[][] psd = new double[frames][N / 2 + 1];
        double[] noise = new double[N / 2 + 1];
        java.util.Arrays.fill(noise, Double.MAX_VALUE);
        double[] re = new double[N], im = new double[N];
        for (int f = 0; f < frames; f++) {
            int off = f * HOP;
            for (int i = 0; i < N; i++) { re[i] = x[off + i] * win[i]; im[i] = 0; }
            fft(re, im, false);
            for (int k = 0; k <= N / 2; k++) {
                double p = re[k] * re[k] + im[k] * im[k];
                psd[f][k] = p;
                if (p < noise[k]) noise[k] = p;
            }
        }

        // 第二遍：谱减 + 重叠相加
        double[] acc = new double[x.length];
        double[] wsum = new double[x.length];
        double[] prevGain = new double[N / 2 + 1];
        java.util.Arrays.fill(prevGain, 1.0);
        for (int f = 0; f < frames; f++) {
            int off = f * HOP;
            for (int i = 0; i < N; i++) { re[i] = x[off + i] * win[i]; im[i] = 0; }
            fft(re, im, false);
            for (int k = 0; k <= N / 2; k++) {
                double p = psd[f][k];
                double np = noise[k] * 1.35;           // 噪声估计略上浮
                double mag = Math.sqrt(p);
                double nmag = Math.sqrt(np);
                double g = (mag > strength * nmag)
                        ? (mag - strength * nmag) / mag
                        : 0.08;                         // 噪声底限幅，留 8%
                // 帧间平滑，抑制 musical noise
                g = 0.55 * prevGain[k] + 0.45 * g;
                prevGain[k] = g;
                re[k] *= g;
                im[k] *= g;
            }
            for (int k = 1; k < N / 2; k++) { re[N - k] = re[k]; im[N - k] = -im[k]; }
            fft(re, im, true);
            for (int i = 0; i < N; i++) {
                acc[off + i] += re[i] * win[i];
                wsum[off + i] += win[i] * win[i];
            }
        }
        for (int i = 0; i < x.length; i++) {
            x[i] = (wsum[i] > 1e-6) ? acc[i] / wsum[i] : x[i];
        }
    }

    /** 原地 FFT / IFFT（迭代 cooley-tukey，N 必须为 2 的幂） */
    private static void fft(double[] re, double[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = (inverse ? 2 : -2) * Math.PI / len;
            double wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j, v = u + len / 2;
                    double tr = re[v] * cr - im[v] * ci;
                    double ti = re[v] * ci + im[v] * cr;
                    re[v] = re[u] - tr; im[v] = im[u] - ti;
                    re[u] += tr;        im[u] += ti;
                    double ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
        if (inverse) {
            for (int i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
        }
    }

    /**
     * 分帧 RMS AGC：每 20ms 根据短时能量计算增益，attack 快、release 慢，
     * 再对逐帧增益做线性插值，避免帧边界跳变产生的「泵浦效应」。
     */
    private static void agcRms(double[] x, int rate, double target, boolean smooth) {
        final int FRAME = rate / 50;
        int frames = (x.length + FRAME - 1) / FRAME;
        double[] gain = new double[frames + 1];
        double g = 1.0;
        for (int f = 0; f < frames; f++) {
            int start = f * FRAME, end = Math.min(start + FRAME, x.length);
            double sum = 0;
            for (int i = start; i < end; i++) sum += x[i] * x[i];
            double rms = Math.sqrt(sum / Math.max(1, end - start));
            double want = (rms > 1) ? target / rms : 1.0;
            want = Math.max(0.35, Math.min(8.0, want));
            // 想放大（声音小）时慢一点，想压低（声音大）时快一点
            double k = want > g ? 0.18 : 0.65;
            g += k * (want - g);
            gain[f] = g;
        }
        gain[frames] = gain[frames - 1];
        for (int f = 0; f < frames; f++) {
            int start = f * FRAME, end = Math.min(start + FRAME, x.length);
            for (int i = start; i < end; i++) {
                double t = (double) (i - start) / (end - start);
                x[i] *= gain[f] * (1 - t) + gain[f + 1] * t;
            }
        }
    }

    /** tanh 软限幅：超过门限的部分平滑压缩，不产生硬削波失真 */
    private static void softClip(double[] x, double knee) {
        for (int i = 0; i < x.length; i++) {
            double v = x[i];
            if (v > knee)  x[i] = knee + (32767 - knee) * Math.tanh((v - knee) / (32767 - knee));
            else if (v < -knee) x[i] = -knee + (-32768 + knee) * Math.tanh((v + knee) / (-32768 + knee));
        }
    }

    /** 保留旧方法名兼容 */
    public static byte[] normalize(byte[] pcm, float gain) {
        byte[] out = new byte[pcm.length];
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8);
            if (s >= 0x8000) s -= 0x10000;
            int v = (int) (s * gain);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            out[i] = (byte) (v & 0xFF);
            out[i + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return out;
    }

    /* ================================================================
       车外输出音量：三条播放链共用的单一数据源（2026-11-29 建，2026-12-05 修订）
       ----------------------------------------------------------------
       原实现解决的是「/api/volume 只写 sp、实时/悬浮球两条链不读」的断链。
       2026-12-05 用户实车反馈「车外音量调到 10，喊话仍明显比音效库预设
       音效小非常多」。落盘 PCM 量测（out/diag/rec_out.pcm）：
         实时喊话   峰值 -7.07dBFS、整体 RMS -36.25dBFS、crest 29dB
         预设音效   10 档 normalize 到峰值 0dBFS，压缩音频 RMS 约 -12dBFS
       差 7~24dB，根因两层：
         ① 原来「乘 outputGain 后按整片峰值等比回收到 0.94」——只要放大后
            峰值过线，回收系数 k 就把 g 抵消掉；DSP 输出偏大时 5→10 档
            几乎听不出变化，档位形同虚设。
         ② 等比缩放不改变 crest factor。实时语音经 280Hz 高通 / 门 / AGC
            后峰均比 20dB+，平均响度天然远低于压制过的预设音效。
       现在改成「档位线性增益 + 峰值自适应 + tanh 软限幅」：
         · VOLUME_MAX_GAIN 4.0 → 8.0。实测（真实落盘 PCM，10 档）整体 RMS
           +5.2dB、有声帧 +3.9dB；5/7/10 档 RMS -30.2/-27.5/-25.0dBFS，
           档位 5→10 有约 6dB 真实变化。
         · 不再整片等比回收：超过 knee(0.72 满幅) 的波峰由 tanh 平滑压平到
           0.98 满幅，压低 crest、抬高平均响度，且不硬削波破音。
         · byPeak 让「允许放大后的峰值」随档位从 0.55 到 1.5 满幅：小声片
           用满档位增益，大声片自动回落到约 1.7 倍，绝不把正常说话压成方波。
         · 纯静音片(peak<64) 原样返回，绝不把底噪/门内残响抬到满幅。
       闭环安全性：原上限 4.0 来自「AGC_MAX=3 恒定」的最坏估算
       0.063×3×4=0.756。但 AGC 与门互斥——门全开时人声接近满幅、AGC 的
       want=TARGET/rms≈1；AGC 能给到 3 时信号弱，门 40ms 内压到 0.02。
       实际稳态环路 ≈ C(0.063) × 1 × G，G=8 时 0.50，仍有 6dB 余量；
       且 byPeak 只让弱片用满 8 倍。万一实车出现回音，把音量档位调低即可
       （G 与档位严格线性）。预设音效不形成闭环，仍走
       TalkHost.normalize(pcm, level/10) 峰值归一化，两条链 10 档峰值一致。
       ================================================================ */
    public static final int VOLUME_DEFAULT = 7;
    /** 0~10 档 → 线性增益 0~8.0。10 档正好是上限，不留「后几档没变化」的死区。 */
    public static final double VOLUME_MAX_GAIN = 8.0;
    /** 0~10 档。TalkHost 在 loadSettings()/api/volume 里读写，其它链只读。 */
    public static volatile int volumeLevel = VOLUME_DEFAULT;

    /** 0~10 档 → 线性增益 0~8.0 */
    public static double outputGain() {
        double g = VOLUME_MAX_GAIN * volumeLevel / 10.0;
        if (g < 0) return 0;
        return g > VOLUME_MAX_GAIN ? VOLUME_MAX_GAIN : g;
    }

    /** 软限幅拐点与上限（满幅的倍数），公开给离线自检断言 */
    public static final double LIMIT_KNEE = 0.72 * 32767.0;
    public static final double LIMIT_CEIL = 0.98 * 32767.0;

    /**
     * DSP 之后统一套用户音量。实时喊话 / 悬浮球 / 方向盘语音键三条链共用。
     * 只对等比放大后的波峰做软限幅，不按整片峰值缩回，档位才真正生效。
     */
    public static byte[] applyOutputVolume(byte[] pcm) {
        int n = pcm.length / 2;
        if (n <= 0) return pcm;
        if (volumeLevel <= 0) return new byte[pcm.length];

        int peak = 0;
        for (int i = 0; i < n; i++) {
            int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            if (v < 0) v = -v;
            if (v > peak) peak = v;
        }
        if (peak < 64) return pcm;      // 纯静音/底噪片：原样，绝不抬起来

        double frac = volumeLevel / 10.0;
        double g = outputGain();
        // 允许放大后的峰值（×满幅）随档位 0.55→1.5；大声片自动回落，防压成方波
        double ceil = 0.55 + 0.95 * frac;
        double byPeak = ceil * 32767.0 / peak;
        if (g > byPeak) g = byPeak;

        double knee = LIMIT_KNEE, span = LIMIT_CEIL - LIMIT_KNEE;
        byte[] out = new byte[pcm.length];
        for (int i = 0; i < n; i++) {
            int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            double a = v * g;
            if (a > knee)       a = knee + span * Math.tanh((a - knee) / span);
            else if (a < -knee) a = -knee - span * Math.tanh((-a - knee) / span);
            int s = (int) Math.round(a);
            if (s > 32767) s = 32767;
            else if (s < -32768) s = -32768;
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    private static void putAscii(ByteBuffer bb, String s) {
        for (int i = 0; i < s.length(); i++) bb.put((byte) s.charAt(i));
    }
}
