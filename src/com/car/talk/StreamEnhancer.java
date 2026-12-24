package com.car.talk;

/**
 * 流式语音增强选件（纯自研，通用信号处理原理；2026-12-24 补作者预留口子）。
 *
 * 两个独立、默认关闭的模块，互不耦合，也不改动已实车定稿的 AGC_MAX=3 / 门 / AEC 状态机：
 *   1. {@link NoiseReducer} —— 跨片重叠相加（OLA）的短时谱减，针对马路风噪等
 *      宽带稳态噪声。噪声谱用「每频点最小值跟踪 + 缓慢上升」估计，不需要开头
 *      静音；增益下限 0.40 且帧间平滑，抑制 musical noise，不吞人声。
 *   2. {@link VirtualBass} —— 把 100~200Hz 的基频能量经全波整流搬到 200~400Hz，
 *      给被高通压住的低频补厚度，同时**不**抬高 100~200Hz 本身的声学耦合
 *      （实测那一段是最容易自激的频段）。
 *
 * 两者都按分片流式推进、状态跨片保持，默认关闭时处理链与旧版逐字节一致。
 */
final class StreamEnhancer {

    /* ---------- 1. 流式谱减降噪 ---------- */

    static final class NoiseReducer {
        private static final int N = 256;      // 8k 下 32ms 窗
        private static final int HOP = 128;    // 16ms 帧移
        /* 增益下限 -8dB：太狠会产生「音乐噪声」并削薄辅音 */
        private static final double G_MIN = 0.40;
        private static final double ALPHA = 0.95;
        private static final double SMOOTH = 0.60;
        private static final double NOISE_UP = 0.998;   // 噪声谱缓慢跟随环境变化

        private final double[] win = new double[N];
        private final double[] noise = new double[N / 2 + 1];
        private final double[] prevGain = new double[N / 2 + 1];
        private final double[] re = new double[N], im = new double[N];
        /** 上一片末尾 HOP 个原始输入（供本片首帧跨片重叠） */
        private final double[] tailIn = new double[HOP];
        private boolean primed = false;

        NoiseReducer() {
            for (int i = 0; i < N; i++) {
                win[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1));
            }
            java.util.Arrays.fill(prevGain, 1.0);
        }

        /**
         * 就地处理一片（要求 n 为 HOP 的整数倍；8k 下 960ms=7680=60×128）。
         * ext = [tailIn(HOP), buf(n)]，帧 f 从 ext[f*HOP] 起取 N 点，
         * 重建后 acc[j] 对应 buf[j-HOP]，故输出取 acc[HOP..HOP+n-1]。
         * 只跨片保留原始输入，无需保留 acc/wsum，帧边界由汉宁窗互补保证无阶跃。
         */
        void process(double[] buf, int n) {
            if (n <= 0 || n % HOP != 0) return;
            int total = HOP + n;
            double[] ext = new double[total];
            System.arraycopy(tailIn, 0, ext, 0, HOP);
            System.arraycopy(buf, 0, ext, HOP, n);
            double[] acc = new double[total];
            double[] wsum = new double[total];

            int frames = n / HOP;
            for (int f = 0; f < frames; f++) {
                int off = f * HOP;
                for (int i = 0; i < N; i++) { re[i] = ext[off + i] * win[i]; im[i] = 0; }
                fft(false);
                for (int k = 0; k <= N / 2; k++) {
                    double p = re[k] * re[k] + im[k] * im[k];
                    if (!primed) {
                        noise[k] = p;
                    } else if (p < noise[k]) {
                        noise[k] = p;                       // 最小值跟踪：抓到安静底噪
                    } else {
                        noise[k] = NOISE_UP * noise[k] + (1 - NOISE_UP) * p;
                    }
                    double mag = Math.sqrt(p);
                    double nmag = Math.sqrt(noise[k]) * 1.15;
                    double g = (mag > 1e-3) ? Math.max(G_MIN, 1 - ALPHA * nmag / mag) : 1.0;
                    g = SMOOTH * prevGain[k] + (1 - SMOOTH) * g;
                    prevGain[k] = g;
                    re[k] *= g;
                    im[k] *= g;
                }
                for (int k = 1; k < N / 2; k++) { re[N - k] = re[k]; im[N - k] = -im[k]; }
                fft(true);
                for (int i = 0; i < N; i++) {
                    int out = off + i;
                    acc[out] += re[i] * win[i];
                    wsum[out] += win[i] * win[i];
                }
            }
            primed = true;
            for (int i = 0; i < n; i++) {
                int idx = HOP + i;
                buf[i] = (wsum[idx] > 1e-6) ? acc[idx] / wsum[idx] : buf[i];
            }
            System.arraycopy(ext, n, tailIn, 0, HOP);
        }

        private void fft(boolean inverse) {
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
    }

    /* ---------- 2. 虚拟低音（100~200Hz → 200~400Hz） ---------- */

    static final class VirtualBass {
        private final double[] lo, hi, bpLo, bpHi;
        private final double[] zP = new double[2];   // 100Hz 高通
        private final double[] zN = new double[2];   // 200Hz 低通
        private final double[] zR = new double[2];   // 180Hz 高通（去整流直流）
        private final double[] zO = new double[2];   // 420Hz 低通

        /** 合成系数：整流后 2f 分量约 0.64×原低频幅度，0.55 相当于补 -10dB 厚度 */
        private static final double GAIN = 0.55;

        VirtualBass(int rate) {
            lo = hp(rate, 100.0);
            hi = lp(rate, 200.0);
            bpLo = hp(rate, 180.0);
            bpHi = lp(rate, 420.0);
        }

        /** 返回与输入等长的谐波分量（调用方叠加到高通之后的语音上） */
        double[] harmonics(double[] in, int n) {
            double[] out = new double[n];
            for (int i = 0; i < n; i++) {
                double v = biquad(in[i], lo, zP);
                v = biquad(v, hi, zN);
                double rect = Math.abs(v);            // 全波整流 → 产生 2f、4f 谐波
                double h = biquad(rect, bpLo, zR);
                h = biquad(h, bpHi, zO);
                out[i] = GAIN * h;
            }
            return out;
        }
    }

    private static double biquad(double in, double[] c, double[] z) {
        double o = c[0] * in + z[0];
        z[0] = c[1] * in - c[3] * o + z[1];
        z[1] = c[2] * in - c[4] * o;
        return o;
    }

    private static double[] hp(double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha;
        return new double[]{
            ((1 + cos) / 2) / a0, (-(1 + cos)) / a0, ((1 + cos) / 2) / a0,
            (-2 * cos) / a0, (1 - alpha) / a0
        };
    }

    private static double[] lp(double rate, double fc) {
        double w = 2 * Math.PI * fc / rate;
        double cos = Math.cos(w), alpha = Math.sin(w) / (2 * 0.707);
        double a0 = 1 + alpha;
        return new double[]{
            ((1 - cos) / 2) / a0, (1 - cos) / a0, ((1 - cos) / 2) / a0,
            (-2 * cos) / a0, (1 - alpha) / a0
        };
    }
}
